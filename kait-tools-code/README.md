# kait-tools-code

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

One read tool, `run_python`, runs a Python program the model wrote in a new
Docker container with no network, no path of your machine and fixed limits,
and returns what it printed and the files it wrote.

The kernel is shared with the machine, so a container is a weaker
boundary than a virtual machine. Read
[what it isolates and what it does not](../docs/guide/code-tools.md#what-it-isolates-and-what-it-does-not)
first; the [guide](../docs/guide/code-tools.md) has the settings, the
image, the refusals and what a restart does.

## Add it

At the version of your other Kait modules. It is on Maven Central
after 0.2.0-alpha.2 and is not part of `kait`. It brings no Docker library:
the `docker` command and a Linux Docker daemon are the machine's.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-tools-code:$kaitVersion")
}
```

## Its tests

The tests that start containers are skipped where no container can start.
`./docker-tests.sh` runs them on a machine with a Docker daemon and a
JDK 21.
