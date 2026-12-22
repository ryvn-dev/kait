package dev.ryvn.kait.ktor

/**
 * Builds and reads every id the routes scope, so the format lives in one place: an id of a principal,
 * `kait:<length>:<principal>:<id>`, or of an anonymous caller, `kait:anon:<id>`, and with the plugin's `tenantOf` that
 * id again under its tenant, `kait:t<length>:<tenant>:<scoped id>`. The lengths keep two different pairs from ever
 * making one id.
 */
internal object ScopedIds {
    /** The tenant of every turn owner when the plugin has no `tenantOf`. */
    const val NO_TENANT_OWNER: String = "kait-ktor"

    fun ofPrincipal(principalId: String, id: String): String = "kait:${principalId.length}:$principalId:$id"

    fun ofAnonymous(id: String): String = "kait:anon:$id"

    /** [scoped] under [tenant], or [scoped] itself for no tenant: every tenant is prefixed, one named `kait-ktor` too. */
    fun inTenant(tenant: String?, scoped: String): String =
        if (tenant == null) scoped else "kait:t${tenant.length}:$tenant:$scoped"

    /**
     * True when [id] was scoped under [tenant] by [inTenant], or, for a null [tenant], under none; an id with a
     * malformed tenant prefix belongs to no tenant.
     */
    fun inTenantOf(id: String, tenant: String?): Boolean {
        if (!id.startsWith(TENANT_PREFIX)) return tenant == null
        val (named, _) = splitNamed(id.removePrefix(TENANT_PREFIX)) ?: return false
        return named == tenant
    }

    /** The principal [id] was scoped under by [ofPrincipal], in a tenant or not; null for any other id. */
    fun principalOf(id: String): String? {
        val scoped = if (id.startsWith(TENANT_PREFIX)) splitNamed(id.removePrefix(TENANT_PREFIX))?.second else id
        if (scoped == null || !scoped.startsWith(PREFIX)) return null
        return splitNamed(scoped.removePrefix(PREFIX))?.first
    }

    /** The name and the rest of `<length>:<name>:<rest>`, or null when [text] is not of that form. */
    private fun splitNamed(text: String): Pair<String, String>? {
        val length = text.substringBefore(':', "").toIntOrNull() ?: return null
        val named = text.substringAfter(':', "")
        if (length <= 0 || named.length <= length || named[length] != ':') return null
        return named.substring(0, length) to named.substring(length + 1)
    }

    private const val PREFIX = "kait:"
    private const val TENANT_PREFIX = "kait:t"
}
