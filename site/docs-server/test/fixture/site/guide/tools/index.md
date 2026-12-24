# Tools

A tool that changes anything is a write tool; one that only reads is a read tool.

## Write tools

A write tool needs `allow` and an idempotency key. Make the key from the business operation, such as the order,
and not from a request id: the system you write to drops the repeat.

### When the outcome is unknown

A handler that fails after the call left ends the write as unknown, KAIT-E123. Ask the other system before a retry.

## Read tools

A read tool may run again, so it changes nothing.

### Example

A read tool that looks up a room.

## Durable steps

A write outside a tool belongs in a durable step.

### Example

A durable step that books a room.
