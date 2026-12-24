# Start

Add the dependency and write a first agent. No key is needed: the fake model answers.

## Install

Put `kait-core` and `kait-test` on the class path.

```kotlin
// # Not a heading: this line is code.
dependencies { implementation("dev.ryvn.kait:kait-core:0.2.0") }
```

## A first agent

Create an agent with `createAgent { }` and call `invoke`. It stops after eight model rounds.
