# Two-tenant Ktor recipe and test kit

One Kait agent served to two tenants (Acme and Globex) over Ktor, with the
tenant boundary enforced by typed context and tool gates — never by the
prompt, and never by anything the client sends. Includes a copy-and-modify
test kit (`TwoTenantTestKit`) for proving the boundary holds.

How isolation works:

- **Authentication decides the tenant.** Basic auth validates
  `user@tenant` logins and produces a `TenantPrincipal`. Note `alice@acme`
  and `alice@globex` are different people who happen to share a user name.
- **History is namespaced by principal.** `principalId` returns
  `tenant:user`, so both Alices can use the same client `conversationId`
  (`"shared"`) and still get separate histories. The client-supplied
  conversation id is never identity, and a crafted id that looks like
  another tenant's namespace reaches nothing.
- **Tools see the tenant as typed context.** `agentWithContext` resolves a
  `TenantCaller(tenant, user)` from the authenticated principal on every
  request. `lookup_order` checks `allow` against the caller's tenant and
  only then reads that tenant's orders, so the same order id resolves to
  each tenant's own order, and another tenant's order is denied without
  executing the lookup or revealing its contents.

Run it (offline echo model unless `OPENAI_API_KEY` is set, default model
`gpt-6-luna`):

```bash
./gradlew :examples:ktor-two-tenant:run
./gradlew :examples:ktor-two-tenant:test
```

```bash
curl -u alice@acme:acme-alice -H 'Content-Type: application/json' \
  -d '{"message":"Where is order-1?","conversationId":"shared"}' localhost:8080/chat
curl -u alice@globex:globex-alice -H 'Content-Type: application/json' \
  -d '{"message":"Where is order-1?","conversationId":"shared"}' localhost:8080/chat
```

The test kit lives in `src/test/.../TwoTenantTestKit.kt`: `twoTenantTest`
runs the real module under Ktor's test host with a `FakeModel`, and the kit
chats as each tenant's users (`TenantUser.acmeAlice`,
`TenantUser.globexAlice`, ...) with `chat`/`chatText` plus `assertSees` /
`assertDoesNotSee` / `assertUnauthorized`. Copy it and point it at your own
module and logins.

Tests cover separate histories for the same user name and conversation id
across tenants, a crafted conversation id failing to reach another tenant's
history, the same order id resolving inside each caller's tenant, a
cross-tenant order being denied with zero lookups executed and no content
leaked, and wrong-password or unknown-tenant logins being rejected before
the agent runs.

Decision notes: demo passwords are hard-coded for the recipe — swap the
`validate` block for your real identity provider and keep the principal
shape. Denial reasons say "not found in your tenant" rather than confirming
the order exists elsewhere. One agent instance serves both tenants; per-
request identity travels in typed context, so tools never close over
request state.
