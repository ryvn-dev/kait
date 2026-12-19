rootProject.name = "kait"

include(":kait")
include(":kait-core")
include(":kait-middleware")
include(":kait-openai")
include(":kait-ktor")
include(":kait-mcp")
include(":kait-store-jdbc")
include(":kait-test")
include(":dokka-experimental")
project(":dokka-experimental").projectDir = file("gradle/dokka-experimental")
include(":examples:live-test")
include(":examples:benchmark")
include(":examples:ktor-chat")
include(":examples:structured-output")
include(":examples:fake-model-testing")
include(":examples:ktor-streaming-middleware")
include(":examples:plan-and-execute")

include(":examples:react-chat")

include(":examples:booking")
include(":examples:evaluate-then-grow")
