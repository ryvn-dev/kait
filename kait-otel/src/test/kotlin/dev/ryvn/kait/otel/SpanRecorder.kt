package dev.ryvn.kait.otel

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanBuilder
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The OpenTelemetry SDK recording into memory, with a count of the spans started and not yet ended. */
internal class SpanRecorder(exporter: SpanExporter? = null) {
    private val memory = InMemorySpanExporter.create()
    private val open = AtomicInteger()

    val tracer: Tracer = SdkTracerProvider.builder()
        .addSpanProcessor(
            object : SpanProcessor {
                override fun onStart(parentContext: Context, span: ReadWriteSpan) { open.incrementAndGet() }
                override fun isStartRequired() = true
                override fun onEnd(span: ReadableSpan) { open.decrementAndGet() }
                override fun isEndRequired() = true
            },
        )
        .addSpanProcessor(SimpleSpanProcessor.create(exporter ?: memory))
        .build()
        .get("kait-otel-test")

    val openSpans: Int get() = open.get()
    val spans: List<SpanData> get() = memory.finishedSpanItems

    fun named(name: String): List<SpanData> = spans.filter { it.name == name }

    fun reset() = memory.reset()
}

internal val SpanData.attributeMap: Map<String, Any> get() = attributes.asMap().entries.associate { (key, value) -> key.key to value }

/** This tracer with [change] applied to every span it starts, given the span's name. */
internal fun Tracer.changingSpans(change: (name: String, span: Span) -> Span): Tracer {
    val real = this
    return object : Tracer {
        override fun spanBuilder(spanName: String): SpanBuilder {
            val builder = real.spanBuilder(spanName)
            lateinit var changed: SpanBuilder
            changed = Proxy.newProxyInstance(SpanBuilder::class.java.classLoader, arrayOf(SpanBuilder::class.java)) { _, method, args ->
                val result = try {
                    method.invoke(builder, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
                when {
                    method.name == "startSpan" -> change(spanName, result as Span)
                    method.returnType == SpanBuilder::class.java -> changed
                    else -> result
                }
            } as SpanBuilder
            return changed
        }
    }
}

/** [span] with [onEnd] called on every end, also the repeated ones the SDK ignores. */
internal class EndObservedSpan(private val span: Span, private val onEnd: () -> Unit) : Span by span {
    override fun end() {
        onEnd()
        span.end()
    }

    override fun end(timestamp: Long, unit: TimeUnit) {
        onEnd()
        span.end(timestamp, unit)
    }
}
