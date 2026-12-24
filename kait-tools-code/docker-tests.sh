#!/usr/bin/env bash
# Runs what kait-tools-code needs a Docker daemon for.
#
#   kait-tools-code/docker-tests.sh [a|c|d]     no argument runs all three groups
#
# Needs a Docker daemon that can start containers, a JDK 21 and this checkout.
# Group A reports what a short program around `docker run` does, and what the daemon does with the flags the module
# uses. Group C prints whole answers of the daemon, without the values of environment variables, proxies, registries, labels
# of the daemon and its name. Both print `<group><n> <name>: OBSERVED <what happened>` and never judge. Group D runs the
# module's own tests.
# Exit 2: nothing was run, and the one line printed says what is missing.
#
# It removes only containers it started, and its one temporary directory. It pulls the image only when it is absent.
set -u

IMAGE=python:3.13-alpine
NET_HOST=${KAIT_A_NET_HOST:-example.com}
RUN_TAG="kait-observe-$$-$RANDOM"
NAMED=""
WORK=""

stop() {
    echo "docker-tests.sh: $1" >&2
    exit 2
}

usage() {
    echo "usage: $0 [a|c|d]" >&2
    exit 2
}

one_line() { tr '\r\n\t' '   ' | tr -s ' ' | sed 's/^ //; s/ $//' | cut -c1-400; }
detail() { sed 's/^/    /'; }
observed() { echo "$1: OBSERVED $2"; }
running() { [ "$(docker inspect --type container --format '{{.State.Running}}' "$1" 2>/dev/null)" = true ]; }
yes_no() { if "$@"; then echo yes; else echo no; fi; }

# A container is this script's when it has a name given here or mounts a directory below $WORK.
mounts_work() {
    docker inspect --type container --format '{{range .Mounts}}{{.Source}} {{end}}' "$1" 2>/dev/null | grep -qF "$(basename "$WORK")/$2"
}

cleanup() {
    trap - EXIT INT TERM
    for pid in $(jobs -p); do kill -9 "$pid" 2>/dev/null; done
    for name in $NAMED; do docker rm --force --volumes "$name" >/dev/null 2>&1; done
    if [ -n "$WORK" ]; then
        for id in $(docker ps --all --quiet --no-trunc 2>/dev/null); do
            if mounts_work "$id" ""; then docker rm --force --volumes "$id" >/dev/null 2>&1; fi
        done
        rm -rf "$WORK"
    fi
}

# Runs a command for at most $1 seconds; exit 124 when it was killed at the limit.
bounded() {
    local limit=$1 pid status waited=0
    shift
    "$@" &
    pid=$!
    while kill -0 "$pid" 2>/dev/null; do
        if [ "$waited" -ge "$((limit * 5))" ]; then
            kill -9 "$pid" 2>/dev/null
            wait "$pid" 2>/dev/null
            return 124
        fi
        sleep 0.2
        waited=$((waited + 1))
    done
    wait "$pid"
    status=$?
    return "$status"
}

# Waits until a container with this name runs, for at most $2 seconds.
wait_running() {
    local tries=$(($2 * 5))
    while [ "$tries" -gt 0 ]; do
        if running "$1"; then return 0; fi
        sleep 0.2
        tries=$((tries - 1))
    done
    return 1
}

require_docker() {
    command -v docker >/dev/null 2>&1 || stop "no docker command was found on the PATH; nothing was run."
    local answer
    answer=$(docker info --format '{{.ServerVersion}}' 2>&1) ||
        stop "'docker info' failed, so no daemon answers and nothing was run: $(printf '%s' "$answer" | one_line)"
    if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
        answer=$(docker pull --quiet "$IMAGE" 2>&1) ||
            stop "'docker pull $IMAGE' failed, so nothing was run: $(printf '%s' "$answer" | one_line)"
    fi
    answer=$(docker run --rm --network none "$IMAGE" true 2>&1) ||
        stop "'docker run --rm --network none $IMAGE true' failed, so no container can start here and nothing was run: $(printf '%s' "$answer" | one_line)"
}

require_jdk() {
    command -v javac >/dev/null 2>&1 && command -v java >/dev/null 2>&1 ||
        stop "no java and javac on the PATH; install a JDK 21. No test was run."
    local version
    version=$(javac -version 2>&1 | sed 's/^javac //; s/[^0-9].*$//')
    [ "${version:-0}" -ge 21 ] 2>/dev/null || stop "javac is version ${version:-unknown}; install a JDK 21. No test was run."
}

### GROUP A

compile_naive() {
    mkdir -p "$WORK/classes"
    cat >"$WORK/Naive.java" <<'JAVA'
import java.nio.file.*;

/** The smallest thing a user writes: run model-written code with `docker run`, return what it printed. */
public class Naive {
    static String runCode(String code) throws Exception {
        Path dir = Files.createTempDirectory("code");
        Files.writeString(dir.resolve("main.py"), code);
        Process p = new ProcessBuilder("docker", "run", "--rm", "-v", dir + ":/work",
                System.getProperty("image", "python:3.13-alpine"), "python3", "/work/main.py")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        return "exit=" + p.waitFor() + "\n" + out;
    }

    public static void main(String[] a) throws Exception {
        long t = System.currentTimeMillis();
        String r = runCode(Files.readString(Path.of(a[0])));
        System.out.println("pid=" + ProcessHandle.current().pid() + " ms=" + (System.currentTimeMillis() - t)
                + " chars=" + r.length());
        System.out.println(r.length() > 600 ? r.substring(0, 600) + "..." : r);
    }
}
JAVA
    javac -encoding UTF-8 -d "$WORK/classes" "$WORK/Naive.java" 2>"$WORK/javac.err" ||
        stop "the program of group A did not compile: $(one_line <"$WORK/javac.err")"
}

# naive <tag> [JVM options]: runs $WORK/<tag>.py through the program; its temporary directories are below $WORK/<tag>.
naive() {
    local tag=$1
    shift
    mkdir -p "$WORK/$tag"
    exec java "$@" "-Djava.io.tmpdir=$WORK/$tag" "-Dimage=$IMAGE" -cp "$WORK/classes" Naive "$WORK/$tag.py"
}

# The container a naive run started: absent from the snapshot $1, and mounting the run's own directory.
naive_container() {
    local id
    for id in $(docker ps --quiet --no-trunc 2>/dev/null); do
        case " $1 " in *" $id "*) continue ;; esac
        if mounts_work "$id" "$2/"; then
            echo "$id"
            return 0
        fi
    done
    return 1
}

# The JSON docker prints, on one line, is cut with sed and grep: a Go template names Go fields, which are not always the keys.
json_value() { grep -oE "\"$1\":(\"[^\"]*\"|\\[[^]]*\\]|[^][{},\"]+)" | head -n 1 | sed 's/^"[^"]*"://'; }

# The names under Runtimes, whose values are objects that can hold JSON as text.
runtime_names() {
    sed -e 's/\\.//g' -e 's/^.*"Runtimes":{//' -e ':a' -e 's/{[^{}]*}/0/g' -e 'ta' -e 's/}.*$//' | grep -oE '"[^"]*":' | tr -d '":' | one_line
}

a0() {
    local key info seen=""
    info=$(docker info --format '{{json .}}' 2>"$WORK/a0.err" | tr -d '\r\n')
    for key in SecurityOptions CgroupDriver CgroupVersion MemoryLimit SwapLimit PidsLimit CpuCfsQuota OSType Driver DefaultRuntime; do
        seen="$seen$key=$(printf '%s' "$info" | json_value "$key") "
    done
    observed "A0 daemon" "${seen}Runtimes=$(printf '%s' "$info" | runtime_names)"
    echo "versions (client, server): $(docker version --format '{{.Client.Version}} {{.Server.Version}}' 2>&1 | one_line)" | detail
    echo "host: $(uname -srm)" | detail
    detail <"$WORK/a0.err"
}

a1() {
    cat >"$WORK/a1.py" <<'PY'
import os
print("uid=%d" % os.getuid())
print([line.strip() for line in open("/proc/self/status") if line.startswith("CapEff")][0])
print("listing=%s" % sorted(os.listdir("/work")))
open("/work/main.py", "w").write("# rewritten by the program\n")
open("/work/created-inside.txt", "w").write("x")
PY
    (bounded 120 naive a1) >"$WORK/a1.out" 2>"$WORK/a1.err"
    local status=$? dir changed=no created=no
    dir=$(ls -d "$WORK"/a1/code* 2>/dev/null | head -n 1)
    if [ -n "$dir" ]; then
        cmp -s "$WORK/a1.py" "$dir/main.py" || changed=yes
        [ -e "$dir/created-inside.txt" ] && created=yes
    fi
    observed "A1 naiveProgramReadsItsMountedHostDirectory" \
        "host main.py rewritten=$changed, file created on the host=$created, $(grep -E '^uid=' "$WORK/a1.out" | one_line), $(grep -E '^CapEff' "$WORK/a1.out" | one_line) (JVM exit $status)"
    cat "$WORK/a1.out" "$WORK/a1.err" | detail
    [ -n "$dir" ] && ls -ln "$dir" | detail
}

a2() {
    case $NET_HOST in
        '' | *[!A-Za-z0-9.:-]*)
            observed "A2 naiveProgramReachesTheNetwork" "nothing: KAIT_A_NET_HOST is not a host name"
            return
            ;;
    esac
    cat >"$WORK/a2.py" <<PY
import socket
try:
    socket.create_connection(("$NET_HOST", 80), timeout=5).close()
    print("result=connected to $NET_HOST:80")
except OSError as e:
    print("result=no connection to $NET_HOST:80: %s: %s" % (type(e).__name__, e))
PY
    (bounded 120 naive a2) >"$WORK/a2.out" 2>&1
    local status=$?
    observed "A2 naiveProgramReachesTheNetwork" "$(sed -n 's/^result=//p' "$WORK/a2.out" | one_line) (JVM exit $status)"
    cat "$WORK/a2.out" | detail
}

a3() {
    local name="$RUN_TAG-a3" limits status
    NAMED="$NAMED $name"
    mkdir -p "$WORK/a3-inspect"
    docker run --rm --detach --name "$name" -v "$WORK/a3-inspect:/work" "$IMAGE" sleep 60 >"$WORK/a3.start" 2>&1
    limits=$(docker inspect --type container --format 'Memory={{.HostConfig.Memory}} MemorySwap={{.HostConfig.MemorySwap}} PidsLimit={{.HostConfig.PidsLimit}}' "$name" 2>&1 | one_line)
    docker rm --force --volumes "$name" >/dev/null 2>&1
    cat >"$WORK/a3.py" <<'PY'
block = bytearray(300 * 1024 * 1024)
for i in range(0, len(block), 4096):
    block[i] = 1
print("touched 300 MB")
PY
    (bounded 120 naive a3) >"$WORK/a3.out" 2>&1
    status=$?
    observed "A3 naiveProgramHasNoMemoryLimit" "$limits; a program that touches 300 MB ended with $(grep -E '^exit=' "$WORK/a3.out" | one_line) (JVM exit $status)"
    cat "$WORK/a3.out" | detail
}

A4_JVM=""
A4_CONTAINER=""

a4() {
    local before waiting=no
    printf 'import time\nwhile True:\n    time.sleep(1)\n' >"$WORK/a4.py"
    before=$(docker ps --quiet --no-trunc | tr '\n' ' ')
    naive a4 >"$WORK/a4.out" 2>&1 &
    A4_JVM=$!
    sleep 10
    A4_CONTAINER=$(naive_container "$before" a4)
    kill -0 "$A4_JVM" 2>/dev/null && waiting=yes
    observed "A4 naiveProgramNeverEnds" "after 10 s: JVM still waiting=$waiting, container running=$([ -n "$A4_CONTAINER" ] && echo yes || echo no)"
    cat "$WORK/a4.out" | detail
}

a5() {
    local dir labels state
    if [ -z "$A4_CONTAINER" ]; then
        observed "A5 naiveProgramLeavesContainerWhenJvmIsKilled" "nothing: A4 left no running container to look at"
        kill -9 "$A4_JVM" 2>/dev/null
        wait "$A4_JVM" 2>/dev/null
        return
    fi
    kill -9 "$A4_JVM" 2>/dev/null
    wait "$A4_JVM" 2>/dev/null
    sleep 5
    state=$(yes_no running "$A4_CONTAINER")
    labels=$(docker inspect --type container --format '{{json .Config.Labels}}' "$A4_CONTAINER" 2>&1 | one_line)
    dir=$(ls -d "$WORK"/a4/code* 2>/dev/null | head -n 1)
    observed "A5 naiveProgramLeavesContainerWhenJvmIsKilled" \
        "5 s after SIGKILL of the JVM: container still running=$state, labels=$labels, host temp directory still there=$([ -n "$dir" ] && echo yes || echo no)"
    docker rm --force --volumes "$A4_CONTAINER" >/dev/null 2>&1
}

a6() {
    local name="$RUN_TAG-a6" bytes=0 tries=40 driver
    NAMED="$NAMED $name"
    mkdir -p "$WORK/a6"
    printf 'import sys, time\nfor _ in range(5):\n    sys.stdout.write("x" * 1048575 + "\\n")\nsys.stdout.flush()\ntime.sleep(120)\n' >"$WORK/a6/main.py"
    docker run --rm --name "$name" -v "$WORK/a6:/work" "$IMAGE" python3 /work/main.py >/dev/null 2>"$WORK/a6.err" &
    wait_running "$name" 30
    while [ "$tries" -gt 0 ]; do
        bytes=$(docker logs "$name" 2>/dev/null | wc -c | tr -d ' ')
        [ "$bytes" -ge 5242880 ] && break
        sleep 0.5
        tries=$((tries - 1))
    done
    driver=$(docker inspect --type container --format '{{.HostConfig.LogConfig.Type}}' "$name" 2>&1 | one_line)
    observed "A6 naiveProgramLogsOutputOnTheHost" "log driver=$driver, docker logs gives $bytes bytes while the program sleeps (it printed 5242880)"
    detail <"$WORK/a6.err"
    docker kill "$name" >/dev/null 2>&1
    docker rm --force --volumes "$name" >/dev/null 2>&1
    wait "$!" 2>/dev/null
}

a7() {
    local status
    printf 'import sys\nline = "x" * 1048575 + "\\n"\nfor _ in range(500):\n    sys.stdout.write(line)\n' >"$WORK/a7.py"
    (bounded 300 naive a7 -Xmx256m) >"$WORK/a7.out" 2>"$WORK/a7.err"
    status=$?
    observed "A7 naiveProgramHoldsAllOutputInTheHeap" "500 MB of output with -Xmx256m: JVM exit $status, first line of its stderr: $(head -n 1 "$WORK/a7.err" | one_line)"
    cut -c1-200 "$WORK/a7.out" | head -n 3 | detail
}

a8() {
    local first second differ=no
    printf 'import random\nprint("number=%%d" %% random.randrange(10**12))\n' >"$WORK/a8.py"
    (bounded 120 naive a8) >"$WORK/a8.1" 2>&1
    (bounded 120 naive a8) >"$WORK/a8.2" 2>&1
    first=$(grep -E '^number=' "$WORK/a8.1" | one_line)
    second=$(grep -E '^number=' "$WORK/a8.2" | one_line)
    [ "$first" != "$second" ] && differ=yes
    observed "A8 naiveProgramRunsTheSameCallTwice" "first JVM: ${first:-no number}, second JVM: ${second:-no number}, they differ=$differ"
}

a9() {
    local status
    NAMED="$NAMED $RUN_TAG-a9"
    mkdir -p "$WORK/a9"
    docker run --rm --name "$RUN_TAG-a9" -v "$WORK/a9:/work" "$IMAGE" \
        sh -c 'dd if=/dev/zero of=/var/tmp/fill bs=1M count=200 2>&1; echo "dd exit=$?"; df -k /var/tmp | tail -n 1' >"$WORK/a9.out" 2>&1
    status=$?
    observed "A9 naiveProgramCanFillTheWritableLayer" "200 MB to /var/tmp: $(grep -E '^dd exit=' "$WORK/a9.out" | one_line), container exit $status, df: $(tail -n 1 "$WORK/a9.out" | one_line)"
    detail <"$WORK/a9.out"
}

a10() {
    local status
    NAMED="$NAMED $RUN_TAG-a10"
    docker run --rm --name "$RUN_TAG-a10" --network none --memory 64m --memory-swap 64m --tmpfs /work:rw,size=128m "$IMAGE" \
        sh -c 'dd if=/dev/zero of=/work/f bs=1M count=100; echo exit=$?' >"$WORK/a10.out" 2>&1
    status=$?
    observed "A10 tmpfsIsChargedToTheMemoryLimitOrNot" "100 MB into a 128 MB tmpfs under a 64 MB memory limit: $(grep -E '^exit=' "$WORK/a10.out" | one_line), container exit $status"
    detail <"$WORK/a10.out"
}

a11() {
    local name="$RUN_TAG-a11" client
    NAMED="$NAMED $name"
    docker run --rm --name "$name" "$IMAGE" sleep 60 >"$WORK/a11.out" 2>&1 &
    client=$!
    if ! wait_running "$name" 30; then
        observed "A11 containerOutlivesAKilledClient" "nothing: the container was not running after 30 s: $(one_line <"$WORK/a11.out")"
        return
    fi
    kill -9 "$client" 2>/dev/null
    wait "$client" 2>/dev/null
    sleep 3
    observed "A11 containerOutlivesAKilledClient" "3 s after SIGKILL of the docker client: container still running=$(yes_no running "$name")"
    docker rm --force --volumes "$name" >/dev/null 2>&1
}

# hardened_create <name> <bytes of memory> <script> [flags]: the module's own `docker create` line. Of a flag given twice
# docker takes the last.
hardened_create() {
    local name=$1 memory=$2 script=$3
    shift 3
    docker create \
        --name "$name" \
        --label dev.ryvn.kait.code=1 \
        --label "dev.ryvn.kait.code.deadline=$(($(date +%s) + 95))" \
        --label dev.ryvn.kait.code.key=observation \
        --pull never \
        --network none \
        --read-only \
        --tmpfs /work:rw,noexec,nosuid,nodev,size=67108864,uid=65534,gid=65534,mode=0700 \
        --tmpfs /tmp:rw,noexec,nosuid,nodev,size=16m \
        --workdir /work \
        --env HOME=/work \
        --env HTTP_PROXY= \
        --env HTTPS_PROXY= \
        --env FTP_PROXY= \
        --env NO_PROXY= \
        --env ALL_PROXY= \
        --env http_proxy= \
        --env https_proxy= \
        --env ftp_proxy= \
        --env no_proxy= \
        --env all_proxy= \
        --user 65534:65534 \
        --cap-drop ALL \
        --security-opt no-new-privileges \
        --security-opt seccomp=builtin \
        --memory "$memory" \
        --memory-swap "$memory" \
        --pids-limit 64 \
        --cpus 1 \
        --ulimit nofile=256:256 \
        --ulimit core=0 \
        --ulimit msgqueue=0:0 \
        --ipc none \
        --init \
        --log-driver none \
        --interactive \
        --entrypoint /bin/sh \
        "$@" \
        "$(docker image inspect --format '{{.Id}}' "$IMAGE")" -c "$script" kait-code 30
}

a12() {
    local name status field
    name="kait-code-$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')"
    NAMED="$NAMED $name"
    hardened_create "$name" 536870912 true >"$WORK/a12.out" 2>"$WORK/a12.err"
    status=$?
    observed "A12 hardenedCreateLineIsAccepted" "docker create exit $status, stdout: $(one_line <"$WORK/a12.out"), stderr: $(if [ -s "$WORK/a12.err" ]; then one_line <"$WORK/a12.err"; else echo empty; fi)"
    if [ "$status" -eq 0 ]; then
        for field in HostConfig.NetworkMode HostConfig.ReadonlyRootfs HostConfig.CapAdd HostConfig.CapDrop HostConfig.SecurityOpt \
            HostConfig.Privileged HostConfig.Memory HostConfig.MemorySwap HostConfig.PidsLimit HostConfig.NanoCpus HostConfig.IpcMode \
            HostConfig.Ulimits HostConfig.Tmpfs HostConfig.Binds HostConfig.LogConfig.Type Mounts Config.User Image; do
            echo "$field=$(docker inspect --type container --format "{{json .$field}}" "$name" 2>&1 | one_line)" | detail
        done
        # Names only: the client may add proxy settings of its own, and their values can hold a password.
        echo "names in Config.Env=$(docker inspect --type container --format '{{range .Config.Env}}{{println .}}{{end}}' "$name" 2>&1 | sed 's/=.*//' | one_line)" | detail
    fi
    docker rm --force --volumes "$name" >/dev/null 2>&1
}

group_a() {
    require_jdk
    compile_naive
    a0
    a1
    a2
    a3
    a4
    a5
    a6
    a7
    a8
    a9
    a10
    a11
    a12
}

### GROUP C
#
# Prints whole answers of the daemon, for the ones the module's tests with a fake docker command hold.

# Reads JSON on one line. The value of a key that matches the pattern $1, in lower case, becomes "REDACTED" unless it is
# empty, and of each variable under "Env" only the name stays.
redacted() {
    awk -v pattern="$1" '
        # The position after the string, or after the value, that starts at i.
        function string_end(i) {
            for (i++; i <= length(s); i++) {
                if (substr(s, i, 1) == "\\") i++
                else if (substr(s, i, 1) == "\"") return i + 1
            }
            return i
        }
        function value_end(i,   c, depth) {
            while (i <= length(s)) {
                c = substr(s, i, 1)
                if (c == "\"") { i = string_end(i); if (!depth) return i; continue }
                if (!depth && c ~ /[],}]/) return i
                if (c ~ /[[{]/) depth++
                if (c ~ /[]}]/ && !--depth) return i + 1
                i++
            }
            return i
        }
        function names(i, end,   next_one, out, item) {
            while (i < end) {
                if (substr(s, i, 1) != "\"") { out = out substr(s, i, 1); i++; continue }
                next_one = string_end(i)
                item = substr(s, i + 1, next_one - i - 2)
                sub(/=.*$/, "=...", item)
                out = out "\"" item "\""
                i = next_one
            }
            return out
        }
        { s = s $0 }
        END {
            for (i = 1; i <= length(s); ) {
                if (substr(s, i, 1) != "\"") { printf "%s", substr(s, i, 1); i++; continue }
                end = string_end(i)
                token = substr(s, i, end - i)
                printf "%s", token
                i = end
                if (substr(s, i, 1) != ":") continue
                printf ":"
                i++
                key = tolower(substr(token, 2, length(token) - 2))
                if (key != "env" && (pattern == "" || key !~ pattern)) continue
                end = value_end(i)
                value = substr(s, i, end - i)
                if (value ~ /^(null|""|\[\]|\{\}|false|true)$/) printf "%s", value
                else if (key == "env") printf "%s", names(i, end)
                else printf "\"REDACTED\""
                i = end
            }
            print ""
        }' | if [ -n "${HOME-}" ] && [ "$HOME" != / ]; then sed "s|$HOME|~|g"; else cat; fi
}

# whole <n and name> <pattern of keys to redact> <docker arguments>: one answer in JSON.
whole() {
    local label=$1 pattern=$2 status
    shift 2
    docker "$@" >"$WORK/c.out" 2>"$WORK/c.err"
    status=$?
    observed "$label" "docker $1 exit $status, $(wc -c <"$WORK/c.out" | tr -d ' ') bytes, stderr: $(errors)"
    redacted "$pattern" <"$WORK/c.out" | detail
}

errors() { if [ -s "$WORK/c.err" ]; then one_line <"$WORK/c.err"; else echo empty; fi; }

# answered <n and name> <command>: its exit code and what it wrote to stderr.
answered() {
    local label=$1 status
    shift
    bounded 60 "$@" >"$WORK/c.out" 2>"$WORK/c.err"
    status=$?
    observed "$label" "exit $status, stderr: $(errors)"
}

# prepared <name> <memory> <script> [flags]: a container by the module's line that cleanup removes.
prepared() {
    NAMED="$NAMED $1"
    hardened_create "$@" >"$WORK/c.id" 2>"$WORK/c.err" || echo "docker create of $1 failed: $(errors)" | detail
}

state_of() { docker inspect --type container --format '{{json .State}}' "$1" 2>&1 | one_line; }

group_c() {
    local name="$RUN_TAG-c" id tab
    tab=$(printf '\t')
    whole "C1 versionAnswer" "" version --format '{{json .}}'
    whole "C2 infoAnswer" 'proxy|^(name|hostname|id|labels|mirrors|registryconfig|swarm)$' info --format '{{json .}}'
    whole "C3 imageInspectAnswer" "" image inspect --format '{{json .}}' "$IMAGE"

    prepared "$name-exit" 536870912 true
    id=$(tr -d '\r\n' <"$WORK/c.id")
    whole "C4 containerInspectAnswer" "" inspect --type container --format '{{json .}}' "$name-exit"
    observed "C5 psLine" "$(docker ps --all --no-trunc --filter label=dev.ryvn.kait.code=1 --format "{{.ID}}$tab{{.Label \"dev.ryvn.kait.code.deadline\"}}" 2>&1 |
        grep -F "${id:-none}" | sed "s/$tab/<TAB>/g" | one_line)"

    bounded 60 docker start --attach --interactive "$name-exit" >/dev/null 2>&1
    observed "C6 stateAfterExit" "$(state_of "$name-exit")"

    prepared "$name-kill" 536870912 'sleep 60'
    docker start "$name-kill" >/dev/null 2>&1
    wait_running "$name-kill" 30
    docker kill "$name-kill" >/dev/null 2>&1
    bounded 30 docker wait "$name-kill" >/dev/null 2>&1
    observed "C7 stateAfterKill" "$(state_of "$name-kill")"

    prepared "$name-oom" 67108864 "python3 -c 'b = bytearray(200 * 1024 * 1024)
for i in range(0, len(b), 4096): b[i] = 1'"
    bounded 60 docker start --attach --interactive "$name-oom" >/dev/null 2>&1
    observed "C8 stateAfterOutOfMemory" "$(state_of "$name-oom")"

    answered "C9 inspectOfAbsentImage" docker image inspect --format '{{json .}}' "$RUN_TAG-absent:none"
    answered "C10 createWithNameInUse" hardened_create "$name-exit" 536870912 true
    answered "C11 killOfExitedContainer" docker kill "$name-exit"
    answered "C12 killOfAbsentContainer" docker kill "$RUN_TAG-absent"
    answered "C13 rmOfAbsentContainer" docker rm --force --volumes "$RUN_TAG-absent"

    prepared "$name-entry" 536870912 true --entrypoint /nonexistent
    answered "C14 startWithoutEntrypoint" docker start --attach --interactive "$name-entry"
    echo "state: $(state_of "$name-entry")" | detail

    NAMED="$NAMED $name-runtime $name-small"
    answered "C15 createWithUnknownRuntime" hardened_create "$name-runtime" 536870912 true --runtime kait-no-such-runtime
    answered "C16 createBelowMinimumMemory" hardened_create "$name-small" 1048576 true
    for id in exit kill oom entry runtime small; do docker rm --force --volumes "$name-$id" >/dev/null 2>&1; done
}

### GROUP D
#
# Needs the network for the Gradle wrapper, the dependencies of the build, two image pulls and one `pip install` in the
# image of examples/code-chart; whatever is there already is not fetched again. The programs under test have no network.
# Two tests wait for a deadline of about a minute each. Two others need a daemon with the runsc runtime or with a user
# namespace, and are skipped on any other.
# Exit 0: nothing failed, and no test that needs the daemon but those two was skipped. Exit 1: a test failed, or the build
# did. Exit 3: nothing failed, but another test that needs the daemon was skipped. A skipped test that needs no daemon
# (one needs root) is counted in its own line and does not change the exit code.

pull_if_absent() {
    docker image inspect "$1" >/dev/null 2>&1 || docker pull "$1" || stop "'docker pull $1' failed, so no test was run."
}

# Prints "passed failed skipped" for the JUnit XML files named, whose root element Gradle writes on one line.
count_results() {
    cat "$@" /dev/null | awk '
        function number(key) { return match($0, " " key "=\"[0-9]+\"") ? substr($0, RSTART + length(key) + 3, RLENGTH - length(key) - 4) + 0 : 0 }
        /^<testsuite / { tests += number("tests"); skipped += number("skipped"); failed += number("failures") + number("errors") }
        END { printf "%d %d %d\n", tests - failed - skipped, failed, skipped }'
}

# Prints "name: reason" for each skipped test in the JUnit XML files named.
list_skipped() {
    cat "$@" /dev/null | awk '
        /<testcase / { name = $0; sub(/^.*<testcase name="/, "", name); sub(/[("].*$/, "", name) }
        /<skipped/ {
            reason = $0
            if (!sub(/^.*<skipped message="/, "", reason)) reason = "no reason given"
            sub(/".*$/, "", reason); sub(/^.*Assumption failed: /, "", reason)
            print name ": " reason
        }' | sed 's/&#10;/ /g; s/&apos;/'"'"'/g; s/&quot;/"/g; s/&gt;/>/g; s/&lt;/</g; s/&amp;/\&/g'
}

group_d() {
    require_jdk
    local root log status passed failed skipped other_passed other_failed other_skipped file module chart sheet reasons unexpected
    root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P) || stop "the repository root was not found; no test was run."
    [ -f "$root/gradlew" ] || stop "$root holds no gradlew, so this is not a checkout; no test was run."
    module="$root/kait-tools-code/build/test-results/test"
    chart="$root/examples/code-chart/build/test-results/test"
    sheet="$root/examples/sheet-chat/build/test-results/test"

    pull_if_absent python:3.13-alpine
    pull_if_absent python:3.13-slim
    docker build -t kait-code-chart:1 "$root/examples/code-chart" ||
        stop "'docker build -t kait-code-chart:1 examples/code-chart' failed, so no test was run."

    mkdir -p "$root/kait-tools-code/build" || stop "$root/kait-tools-code/build cannot be written; no test was run."
    log="$root/kait-tools-code/build/docker-tests.log"
    cat >"$WORK/logging.gradle" <<'GRADLE'
allprojects {
    tasks.withType(Test).configureEach {
        testLogging {
            events 'passed', 'failed', 'skipped'
            exceptionFormat = 'full'
            showStandardStreams = true
        }
    }
}
GRADLE
    # Results of an earlier run must not be counted as this one's.
    rm -f "$module"/TEST-*.xml "$chart"/TEST-*.xml "$sheet"/TEST-*.xml
    # --rerun: the daemon is no input Gradle knows of, so an earlier result would count as up to date.
    (cd "$root" && KAIT_TEST_DOCKER=required ./gradlew --console=plain --continue --init-script "$WORK/logging.gradle" \
        :kait-tools-code:test --rerun :examples:code-chart:test --rerun :examples:sheet-chat:test --rerun) 2>&1 | tee "$log"
    status=${PIPESTATUS[0]}

    local d_files=() other_files=()
    for file in "$module"/TEST-*.xml "$chart"/TEST-*.xml "$sheet"/TEST-*.xml; do
        [ -f "$file" ] || continue
        case ${file##*/} in
            TEST-*.Docker*Test.xml) d_files+=("$file") ;;
            *) other_files+=("$file") ;;
        esac
    done
    read -r passed failed skipped < <(count_results ${d_files[@]+"${d_files[@]}"})
    read -r other_passed other_failed other_skipped < <(count_results ${other_files[@]+"${other_files[@]}"})

    echo
    echo "What the tests saw:"
    cat ${d_files[@]+"${d_files[@]}"} /dev/null | sed -n 's/^.*\(D [A-Za-z]*: OBSERVED .*\)$/\1/p' | sort -u
    echo
    echo "Log: $log"
    echo "Tests of the module that need no daemon: $other_passed passed, $other_failed failed, $other_skipped skipped"
    echo "GROUP D: $passed passed, $failed failed, $skipped skipped"
    reasons=$(list_skipped ${d_files[@]+"${d_files[@]}"})
    [ -z "$reasons" ] || printf '%s\n' "$reasons" | sed 's/^/skipped: /'
    if [ "$status" -ne 0 ] || [ "$failed" -ne 0 ] || [ "$passed" -eq 0 ]; then
        [ "$failed" -ne 0 ] || echo "The build ended with exit code $status; see the log."
        exit 1
    fi
    unexpected=$(printf '%s\n' "$reasons" | grep -cvE '^$|^(runsUnderRunscWhenRegistered|rootlessDaemonPassesTheStartCheck): ')
    [ "$unexpected" -eq 0 ] || exit 3
}

[ "$#" -le 1 ] || usage
case ${1-} in
    a) groups="group_a" ;;
    c) groups="group_c" ;;
    d) groups="group_d" ;;
    '') groups="group_a group_c group_d" ;;
    *) usage ;;
esac

require_docker
WORK=$(mktemp -d "${TMPDIR:-/tmp}/kait-observe.XXXXXX") || stop "no temporary directory could be made; nothing was run."
WORK=$(cd "$WORK" && pwd -P)
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

for group in $groups; do "$group"; done
