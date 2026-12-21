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
        val rest = id.removePrefix(TENANT_PREFIX)
        val length = rest.substringBefore(':', "").toIntOrNull() ?: return false
        val named = rest.substringAfter(':', "")
        if (length <= 0 || named.length <= length || named[length] != ':') return false
        return named.substring(0, length) == tenant
    }

    private const val TENANT_PREFIX = "kait:t"
}
