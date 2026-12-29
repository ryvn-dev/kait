package dev.ryvn.kait.otel

import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.HistogramPointData
import io.opentelemetry.sdk.metrics.data.LongPointData
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader

/** The OpenTelemetry SDK recording into memory. */
internal class MetricRecorder {
    private val reader = InMemoryMetricReader.create()

    val meter: Meter = SdkMeterProvider.builder().registerMetricReader(reader).build().get("kait-otel-test")

    fun metrics(): Map<String, MetricData> = reader.collectAllMetrics().associateBy { it.name }

    /** Each point of [name]: its attributes with how often it was recorded, or for a counter its value. */
    fun points(name: String): Map<Map<String, Any>, Long> = metrics()[name]?.data?.points.orEmpty().associate { point ->
        point.attributes.asMap().entries.associate { (key, value) -> key.key to value } to when (point) {
            is HistogramPointData -> point.count
            is LongPointData -> point.value
            else -> error("no other instrument is used: $point")
        }
    }

    fun histogram(name: String): HistogramPointData = metrics().getValue(name).histogramData.points.single()
}
