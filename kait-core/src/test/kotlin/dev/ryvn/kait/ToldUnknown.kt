package dev.ryvn.kait

/** What a model reads of a write whose outcome is not known, word for word: no key, no code and nothing a developer has to do. */
internal const val TOLD_UNKNOWN = "Error: It is not known whether this was done: it may have taken effect, or it may not. Do not do it again. " +
    "Tell the user that it is not known whether it was done, and that it has to be checked. " +
    "Do not say that it was processed or started."

/** What a model reads of a write that was not sent, because an earlier request for the same write has no known outcome. */
internal const val TOLD_NOT_SENT_AGAIN = "Error: An earlier request for exactly this is still unsettled: it may have taken effect, or it may not. " +
    "It was not sent again. Tell the user that the earlier request is being checked. " +
    "Do not say that it failed, and do not say that it was done."
