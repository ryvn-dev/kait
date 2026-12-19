package dev.ryvn.kait.dokka

import org.jetbrains.dokka.base.DokkaBase
import org.jetbrains.dokka.base.transformers.documentables.DocumentableReplacerTransformer
import org.jetbrains.dokka.links.DRI
import org.jetbrains.dokka.model.AnnotationTarget
import org.jetbrains.dokka.model.Annotations
import org.jetbrains.dokka.model.DAnnotation
import org.jetbrains.dokka.model.DClass
import org.jetbrains.dokka.model.DClasslike
import org.jetbrains.dokka.model.DEnum
import org.jetbrains.dokka.model.DFunction
import org.jetbrains.dokka.model.DInterface
import org.jetbrains.dokka.model.DObject
import org.jetbrains.dokka.model.DProperty
import org.jetbrains.dokka.model.DTypeAlias
import org.jetbrains.dokka.model.properties.WithExtraProperties
import org.jetbrains.dokka.plugability.DokkaContext
import org.jetbrains.dokka.plugability.DokkaPlugin
import org.jetbrains.dokka.plugability.DokkaPluginApiPreview
import org.jetbrains.dokka.plugability.PluginApiPreviewAcknowledgement

/** Shows `@ExperimentalKaitApi` in the signature of every declaration that carries it. */
class ExperimentalApiPlugin : DokkaPlugin() {
    val experimentalApiMarker by extending {
        plugin<DokkaBase>().preMergeDocumentableTransformer providing ::ExperimentalApiMarker
    }

    @DokkaPluginApiPreview
    override fun pluginApiPreviewAcknowledgement(): PluginApiPreviewAcknowledgement = PluginApiPreviewAcknowledgement
}

private val experimentalKaitApi = DRI(packageName = "dev.ryvn.kait", classNames = "ExperimentalKaitApi")

class ExperimentalApiMarker(context: DokkaContext) : DocumentableReplacerTransformer(context) {
    override fun processClassLike(classlike: DClasslike): AnyWithChanges<DClasslike> {
        val result = super.processClassLike(classlike)
        val marked = when (val target = result.target) {
            is DClass -> target.marked()
            is DInterface -> target.marked()
            is DObject -> target.marked()
            is DEnum -> target.marked()
            is DAnnotation -> target.marked()
            else -> null
        }
        return if (marked == null) result else AnyWithChanges(marked, changed = true)
    }

    override fun processFunction(dFunction: DFunction): AnyWithChanges<DFunction> = mark(super.processFunction(dFunction))

    override fun processProperty(dProperty: DProperty): AnyWithChanges<DProperty> = mark(super.processProperty(dProperty))

    override fun processTypeAlias(dTypeAlias: DTypeAlias): AnyWithChanges<DTypeAlias> = mark(super.processTypeAlias(dTypeAlias))

    private fun <T> mark(result: AnyWithChanges<T>): AnyWithChanges<T> where T : AnnotationTarget, T : WithExtraProperties<T> {
        val marked = result.target?.marked() ?: return result
        return AnyWithChanges(marked, changed = true)
    }

    private fun <T> T.marked(): T? where T : AnnotationTarget, T : WithExtraProperties<T> {
        val annotations = extra[Annotations] ?: return null
        @Suppress("DEPRECATION")
        val content = annotations.content
        if (content.values.none { list -> list.any { it.dri == experimentalKaitApi && !it.mustBeDocumented } }) return null
        val documented = content.mapValues { (_, list) ->
            list.map { if (it.dri == experimentalKaitApi) it.copy(mustBeDocumented = true) else it }
        }
        return withNewExtras(extra + Annotations(documented))
    }
}
