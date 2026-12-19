package dev.ryvn.kait.middleware

import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Checks a plain public class that replaced a data class: [variants] names every field,
 * each variant changes exactly its field, and equals, hashCode and toString see every field.
 */
internal fun <T : Any> assertValueContract(base: T, same: T, variants: Map<String, T>) {
    val type = base.javaClass.simpleName
    val fields = base.javaClass.declaredFields
        .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
        .onEach { it.isAccessible = true }
    assertEquals(
        variants.keys.sorted(),
        fields.map { it.name }.sorted(),
        "$type fields changed: give a new field a with function, add it to equals, hashCode and toString, and add a variant here.",
    )
    assertNotSame(base, same)
    assertEquals(base, same)
    assertEquals(base.hashCode(), same.hashCode())
    assertEquals(base.toString(), same.toString())
    for ((name, variant) in variants) {
        for (field in fields) {
            val changed = field.get(variant) != field.get(base)
            assertEquals(field.name == name, changed, "$type variant '$name' changes field '${field.name}'")
        }
        assertNotEquals(base, variant, "$type.equals ignores '$name'")
        assertNotEquals(base.hashCode(), variant.hashCode(), "$type.hashCode ignores '$name'")
        assertTrue("$name=" in variant.toString(), "$type.toString omits '$name'")
        assertNotEquals(base.toString(), variant.toString(), "$type.toString ignores '$name'")
    }
}
