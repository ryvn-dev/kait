# Encrypt stored text

The JDBC stores write what users and models say as plain JSON: messages,
arguments, results, notes, files. With a codec (experimental) every
piece of it goes through your code before it is written and after it is
read, so the database holds what your cipher made. Kait has the hook and
no cipher.

These rules hold with a codec:

- **The store protects a run as before.** It works on the decoded
  content, so leases, limits, approvals and the rule that no write runs
  twice are the same.
- **Ids and the columns the store searches stay readable.** They are
  [listed below](#what-stays-readable). Idempotency keys are among them,
  and those often hold order numbers.
- **Content that cannot be decoded is an error**,
  [KAIT-E259](../errors.md#kait-e259), never an empty value.
- **Old rows need no migration.** A row written without a codec is read
  as it is, and stays plain until it is written again. An old note, cut
  output or file that itself [looks encoded](#content-that-looks-encoded)
  is the exception: it is refused.

## At a glance

| To | Remember |
|---|---|
| [Write a codec](#a-codec-with-aes-gcm) | Two functions over bytes, and a name that you keep. |
| [Switch it on](#switch-it-on) | Every process must be able to read before the first one writes. |
| [Know what is encrypted](#what-goes-through-the-codec) | Nine columns. |
| [Know what is not](#what-stays-readable) | Ids, keys, states, times, tool names. |
| [Change the key](#change-the-key) | The id of the key is in the encrypted bytes; the codec's name stays. |
| [Know the limits](#what-a-codec-does-not-do) | It hides content from a reader of the tables. It does not stop a writer. |

## A codec with AES-GCM

This one uses only the JDK. Your application reads the key, from its
secret store say, and passes it in:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/encrypt/EncryptStoredTextGuideTest.kt#codec -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.StoredContentCodec
import dev.ryvn.kait.store.jdbc.StoredPlace
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM with [keys] by their id. New content is encrypted with the key [current], or stored as it is when that is null. */
class AesGcmCodec(private val keys: Map<Byte, SecretKey>, private val current: Byte?) : StoredContentCodec {
    private val random = SecureRandom()

    override val name = "aes-gcm"

    // The id of the key, a new nonce, and the ciphertext with its tag.
    override fun encode(content: ByteArray, place: StoredPlace): ByteArray? {
        val keyId = current ?: return null
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        return byteArrayOf(keyId) + nonce + cipher(Cipher.ENCRYPT_MODE, keyId, nonce, place).doFinal(content)
    }

    override fun decode(encoded: ByteArray, place: StoredPlace): ByteArray {
        require(encoded.size > NONCE_BYTES) { "The encrypted content is cut off." }
        val nonce = encoded.copyOfRange(1, 1 + NONCE_BYTES)
        val ciphertext = encoded.copyOfRange(1 + NONCE_BYTES, encoded.size)
        return cipher(Cipher.DECRYPT_MODE, encoded[0], nonce, place).doFinal(ciphertext)
    }

    private fun cipher(mode: Int, keyId: Byte, nonce: ByteArray, place: StoredPlace): Cipher {
        val key = requireNotNull(keys[keyId]) { "There is no key with id $keyId." }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(place.id.toByteArray()) // content moved to another row does not decrypt
        }
    }

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
```

Give the same codec to both stores. The file store of the execution
store takes it from there; a `JdbcFileStore` you make yourself has the
same parameter:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/encrypt/EncryptStoredTextGuideTest.kt#stores -->
```kotlin
import dev.ryvn.kait.store.jdbc.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore

val codec = AesGcmCodec(keys = mapOf(1.toByte() to key), current = 1)
val executions = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite, codec = codec)
val conversations = JdbcConversationStore(dataSource, JdbcDialect.Sqlite, codec = codec)
```

### What a codec must hold to

- **Keep the key in memory.** Some calls happen while a transaction
  holds the run's row and a connection: the end of a step, a decision, a
  stop and each part of a file. A codec that asks a key service in each
  call makes the other workers of the run wait for that service.
- **Do not use the store or its connection pool** in the codec: it can
  wait for the connection it is called under.
- **Expect several calls at once.** A `Cipher` is for one of them, so
  the example makes a new one each time.
- **Throw when content does not decode**, and do not quote content in
  the exception. Kait makes it KAIT-E259, with your exception as its
  cause.
- **Bind the ciphertext to `place.id`**, as the example does. A place is
  the table, the column and the whole key of the row.
- **Count your nonces.** Random nonces of 12 bytes are for at most 2^32
  pieces of content under one AES-GCM key, and each save of a run is
  one. Change the key before that.

## Switch it on

A process without the codec cannot read an encrypted row, so every
process has to read before the first one writes:

1. **Give every process the codec, encrypting nothing yet.** When
   `encode` returns null, content is stored as it is. In the example
   that is a codec without a current key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/encrypt/EncryptStoredTextGuideTest.kt#first -->
```kotlin
AesGcmCodec(keys = mapOf(1.toByte() to key), current = null)
```

2. **When the last process without it has ended, set `current = 1`,**
   one process at a time. New rows are encrypted. Old rows are read as
   they are, but for [one case](#content-that-looks-encoded), and a run
   that has both goes on.

A process that was left behind refuses the encrypted rows:

| Process | What it says |
|---|---|
| this version, without a codec, with one of another name, or with another key | [KAIT-E259](../errors.md#kait-e259) for the run, the approval, the conversation or the file; nothing changes |
| 0.3.0-alpha.1 | [KAIT-E217](../errors.md#kait-e217), a payload that is not a JSON object; nothing changes. Read directly, its `stepOutput` and its file store return the encrypted text and bytes as they are |

Clean-up from such a process changes no row it cannot read:

| Call | What it does without the codec |
|---|---|
| `deleteFinishedRuns` | deletes finished runs by state and age, encrypted or not. When it comes to a started step without an end, or a child agent's run, that it cannot read, it throws KAIT-E259 and the call deletes nothing |
| `deleteUnnamedFiles` | throws KAIT-E259 at a run it cannot read and keeps that run's files. Files of runs it went through before, and of runs that are gone, are deleted |
| `deleteConversation`, `delete` of a file store | delete what you name by its id, encrypted or not |
| `migrateSchema` | throws KAIT-E259 at a step without a tool or a key in its columns, and nothing changes |

**Going back.** Set `current = null` again: nothing new is encrypted,
and what is encrypted is still read. Keep the codec until
`deleteFinishedRuns` and your own clean-up of conversations have removed
the last encrypted row.

## Change the key

The id of the key is the first byte the example writes, so it reads
content of every key it has. Keep `name` as it is, and add the new key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/encrypt/EncryptStoredTextGuideTest.kt#new-key -->
```kotlin
AesGcmCodec(keys = mapOf(1.toByte() to oldKey, 2.toByte() to newKey), current = 2)
```

First give every process both keys with the old one as `current`, then
make the new one `current`. A row is written with the new key the next
time it is written at all, and most rows of a finished run never are.
Kait has no command that encrypts old rows again, so keep the old key
for as long as you keep rows of its time.

## What goes through the codec

The names are those with the default prefix `kait_`.

| Table | Columns | What is in them |
|---|---|---|
| `kait_runs` | `payload`, `stop_request` | the state of a turn with its messages; who asked for a stop, and why |
| `kait_steps` | `payload`, `output` | arguments, results and errors of calls; who settled an unknown write, and their note; the whole text of an output that was cut |
| `kait_approvals` | `payload`, `edited_arguments`, `note` | what is asked for, an approver's changes, the note of the decision |
| `kait_file_chunks` | `bytes` | the bytes of files |
| `kait_conversations` | `payload` | the messages, summaries included |

A text column then holds `kait-codec:`, the codec's name, `:` and the
encrypted bytes in Base64, so it takes about a third more room.

### Content that looks encoded

A note, a cut output and a file are stored as they are, so one of them
can look encoded by itself. The other columns hold JSON and cannot. The
form is, for a note or an output, from its first character to its last:
`kait-codec:`, a name of up to 64 letters, digits, `.`, `_` and `-`,
`:` and Base64. For a file it is a part of 1 MiB that starts with
`kait-codec:`, such a name and `:`.

The store writes `kait-codec::` before content of that form, with a
codec or without, and reads it back exactly. So no note and no output
that this version writes can make a run unreadable. A process of
0.3.0-alpha.1 returns such content with the prefix. A note or an output
that already is `kait-codec::` and then that form gets one more. All
other content is written, without a codec, byte for byte as
0.3.0-alpha.1 writes it.

**One case is refused** with [KAIT-E259](../errors.md#kait-e259), also if
you never use a codec: a row of that form that 0.3.0-alpha.1 wrote. A
run with such a note cannot be loaded. For a note or an output, someone
must have typed, or a tool returned, exactly that form. Random bytes in
a file have it less than once in 2^88 parts.

Such a row looks the same as an encrypted one. When it has the name of
the store's own codec, the store lets the codec decode it. The one above
finds that it did not make those bytes and throws, as yours should, and
the store throws KAIT-E259; nothing changes. A codec that does not check
returns other content.

The row is plain if it was stored before any process on these tables had
a codec of the name in the message; `decided_at` of an approval,
`updated_at` of a step and `saved_ms` of a file say when. Put the prefix
before it, and it is read as it was written. For a note:

```sql
UPDATE kait_approvals SET note = 'kait-codec::' || note WHERE run_id = ? AND approval_id = ?;
```

Two more things follow from the form. A note or an output of
0.3.0-alpha.1 that is `kait-codec::` and then that form is read without
the first `kait-codec::`. And a note or an output that starts like the
form and is not Base64 to its end, such as `kait-codec:aes-gcm:hello`,
is plain for every store, also when it is an encrypted one that someone
cut off.

## What stays readable

The store searches, sorts and locks by these, or they come from your
code and not from a user or a model.

| Table | Columns | What is in them |
|---|---|---|
| `kait_runs` | `run_id`, `version`, `status`, `updated_at`, `stop_seen` | the run id; `stop_seen` is a random id |
| `kait_steps` | `run_id`, `step_id`, `step_version`, `state`, `run_version`, `updated_at`, `start_epoch`, `tool`, `idempotency_key`, `outcome` | step ids, which have the id of the call in them; tool names; idempotency keys |
| `kait_approvals` | `run_id`, `approval_id`, `state`, `run_version`, `decided_by`, `decided_at`, `updated_at`, `reference`, `tenant`, `principal`, `expires_at` | who asked, for which tenant, who decided, until when |
| `kait_run_leases` | `run_id`, `mode`, `created`, `epoch`, `nonce`, `until_ms`, `last_ms` | which worker's lease runs until when |
| `kait_run_record_heads` | `run_id`, `record_id`, `next_seq`, `coverage`, `sealed`, `format`, `move_table` | counters of the run record |
| `kait_run_record_events` | `run_id`, `seq`, `event_id`, `at_ms`, `payload` | the run record: kinds of events, counts, tool names; no text |
| `kait_run_record_aliases` | `run_id`, `kind`, `source_key`, `alias` | step ids, approval ids, ids of calls, and a hash of a tool's name and its idempotency key |
| `kait_run_configs` | `config_id`, `payload`, `created_ms` | the agent as your code declares it: tool names, descriptions, limits |
| `kait_limit_totals` | `limit_key`, `used`, `held` | the keys and the totals of your limits: a limit on an amount of money shows the sum |
| `kait_files` | `run_id`, `id`, `bytes`, `saved_ms` | the SHA-256 of a file's content, and its length |
| `kait_file_chunks` | `run_id`, `id`, `at` | the same id |
| `kait_conversations` | `conversation_id`, `version`, `updated_at` | the conversation id |
| `kait_conversations_hwm` | `conversation_id`, `high` | the same id |
| `kait_schema` | `name`, `version` | the version of the tables |
| `kait_conversations_schema` | `name`, `version` | the same |

> **Warning:** An idempotency key is what your code makes of a call's arguments, and it often holds an order number or a
> customer id. So do limit keys, run ids and conversation ids. Where such a number must not be readable, put a keyed
> hash (HMAC) of it in the key instead: the same input still gives the same key. The change is a new key for the same
> write, so make it before the first run, or when no write of the old key can come again.

The id of a file is the hash of its content: someone who has a file can
see that a run kept the same one.

## What a codec does not do

- **It does not stop someone who can write the tables.** Such a person
  can change a state or a time, delete a row, put back an older one of
  the same place, or write a plain row, which the store reads.
- **It does not make encrypted text searchable.** SQL of your own that
  looks into a `payload` finds nothing in an encrypted row.
- **It does not manage keys,** and Kait does not know them.
- **It is only for the JDBC stores.** The in-memory stores write
  nothing down.
- **A store that wraps another one and encrypts what passes is not a way
  to do this:** the inner store has to read leases, limits and approvals
  in the content, and could no longer protect the run.

It does not reach logs, traces, or what was written before: backups, and
old copies of a row that the database has not removed yet.

## What is tested

- `SqliteStoredContentTest` and `PostgresStoredContentTest` in kait-store-jdbc write a different marker into each field
  an application or a model fills and look for it in every column of every table: it is in the columns listed above as
  readable and in no other. They also compare both lists with the tables, resume a turn with plain and encrypted rows,
  and run a process of 0.3.0-alpha.1 on encrypted rows.
- The task `testWithCodec` runs the tests of the stores a second time with a codec that writes other bytes each time.
- `EncryptStoredTextGuideTest` runs the example of this page.
