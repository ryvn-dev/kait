# kait-tools-code

Experimental and unpublished: one read tool, `run_python`, that runs a
Python program the model wrote in a new Docker container with no network,
no path of your machine and fixed limits, and returns what it printed and
the files it wrote.

The kernel is shared with the machine, so a container is a weaker
boundary than a virtual machine. Read
[what it isolates and what it does not](../docs/guide/code-tools.md#what-it-isolates-and-what-it-does-not)
first; the [guide](../docs/guide/code-tools.md) has the settings, the
image, the refusals and what a restart does.

It is not published: use it from this repository with
`implementation(project(":kait-tools-code"))`.

The tests that start containers are skipped where no container can start.
`./docker-tests.sh` runs them on a machine with a Docker daemon and a
JDK 21.
