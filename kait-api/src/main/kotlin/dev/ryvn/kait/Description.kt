package dev.ryvn.kait

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialInfo

/**
 * Experimental: says what a property of a `@Serializable` class means. [text] is written as `description` of that
 * property in the JSON schema the model reads, for tool arguments and typed answers, nested classes included.
 * Encoding and decoding do not change. On an enum entry it has no effect: describe the property that holds the enum.
 */
@ExperimentalKaitApi
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
public annotation class Description(
    /** What the model reads about the property. */
    val text: String,
)
