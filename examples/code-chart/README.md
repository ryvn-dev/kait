# Code chart example

Rows in, chart out. The model writes a Python program that plots `sales.csv`, `run_python` from `kait-tools-code` runs
it in a new Linux container without a network, and the PNG comes back as a file of the answer: `AgentResult.files`
names it, `openFile` reads it, and `main` writes it to a directory.

It needs a Docker daemon and an image with a plotting library. Build the image once, from the repository root (this step
uses the network):

```bash
docker build -t kait-code-chart:1 examples/code-chart
```

The Dockerfile names the version of the plotting library alone; the build resolves that library's own dependencies when it
runs.

Then run it, with a scripted model and no key:

```bash
./gradlew :examples:code-chart:run
./gradlew :examples:code-chart:test
```

`run` prints the media type, the size and the path of the chart, then the model's answer. Without a daemon or without the
image it stops at the start and names what is missing; nothing is pulled.

- The [`Dockerfile`](Dockerfile) is the default image plus one library. Add the libraries your programs need, and no
  secret: a program can read everything in its image.
- `files` hands the program copies, in `/work/in`. Give it only what the caller may see.
- `codeTools` is given no `onFile`, so each file of a program that succeeded is kept for the run with `toolFile`; the
  [files guide](../../docs/guide/files.md) says how long and where.
- The chart was written by the program. Its media type comes from its first bytes, not from its name; treat it as data
  from a stranger before you show it to anyone.
- The kernel is shared with your machine, so a container is a weaker boundary than a virtual machine.

The test is skipped, with its reason, on a machine without the daemon or the image. With `KAIT_TEST_DOCKER=required` it
fails instead.
