# Proof: search a service on LangChain4j

Experimental proof. Not published, not part of the artifact list, no compatibility promise.

Question: can the test of a Java service on LangChain4j 1.25.1 find, repair and keep a history in which a stopped service
tells a guest something wrong, or pays a guest twice, without an adapter?

Answer: yes. The guide page [Search a service on LangChain4j](../../docs/guide/langchain4j.md) walks through it.

| File | What |
| --- | --- |
| `BookingDesk`, `BookingTools` | The service. No line of Kait. The tool is as repaired: a cancelled booking keeps its row, and the tool looks at it when a commit fails. |
| `RecordedBookingTools` | The other repair: the row is deleted and recorded in one transaction, with `kait-store-jdbc`. |
| `RefundTools` | The tool that pays a booking back, as repaired: the booking is the key of its refund. No line of Kait. |
| `BookingDeskTest` | The search, and the folder it keeps its history in. |
| `DeletedBookingTest` | The tool as it was first written: what the search reports, and that the kept history fails when it comes back. |
| `DoubleRefundTest`, `RepeatingRefundTools` | The refund as it was first written: the search finds that it is made twice, and shows the steps. It passes with `RefundTools`. |
| `RecordedBookingTest` | The search passes with the record in the same transaction, and fails with `RecordedWrites` around the deletion. |
| `StopInAToolTest` | LangChain4j returns the text of a stop as an answer, and the search does not take it for one. |

Every Java block of the guide page is code of this proof, which `./gradlew checkDocSnippets` checks. The version of LangChain4j
is pinned in `build.gradle.kts` of this proof only. The tests run offline, on SQLite, with a script in place of the model:

```bash
./gradlew --offline :proofs:langchain4j-host:check
```
