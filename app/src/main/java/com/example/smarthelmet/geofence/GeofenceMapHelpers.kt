package com.example.smarthelmet.geofence

import android.graphics.Color
import androidx.core.graphics.toColorInt
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon

/**
 * Shared MapLibre helpers rendering the geofence with a highlighted translucent
 * fill and a crisp black dotted perimeter line on both drawing and active views.
 */
object GeofenceMapHelpers {

    const val MAP_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"

    const val FILL_SOURCE_ID = "geofence-fill-source"
    const val LINE_SOURCE_ID = "geofence-line-source"
    const val BIKE_MARKER_SOURCE_ID = "geofence-bike-marker-source"

    private const val FILL_LAYER_ID = "geofence-fill-layer"
    private const val LINE_DOTTED_LAYER_ID = "geofence-line-dotted-layer"
    private const val BIKE_DOT_LAYER_ID = "geofence-bike-dot-layer"

    private val HIGHLIGHT_FILL_COLOR = "#7ED4E0".toColorInt()

    fun installGeofenceLayers(
        style: Style,
        includeBikeMarker: Boolean = false
    ) {
        if (style.getSource(FILL_SOURCE_ID) == null) {
            style.addSource(GeoJsonSource(FILL_SOURCE_ID))
        }
        if (style.getSource(LINE_SOURCE_ID) == null) {
            style.addSource(GeoJsonSource(LINE_SOURCE_ID))
        }

        // Always-visible highlighted fill for the enclosed geofence area.
        if (style.getLayer(FILL_LAYER_ID) == null) {
            style.addLayer(
                FillLayer(FILL_LAYER_ID, FILL_SOURCE_ID).withProperties(
                    PropertyFactory.fillColor(HIGHLIGHT_FILL_COLOR),
                    PropertyFactory.fillOpacity(0.28f)
                )
            )
        }

        // Single clean black dotted perimeter line.
        if (style.getLayer(LINE_DOTTED_LAYER_ID) == null) {
            style.addLayer(
                LineLayer(LINE_DOTTED_LAYER_ID, LINE_SOURCE_ID).withProperties(
                    PropertyFactory.lineColor(Color.BLACK),
                    PropertyFactory.lineWidth(4.0f),
                    PropertyFactory.lineDasharray(arrayOf(0.25f, 1.9f)),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                )
            )
        }

        if (includeBikeMarker) {
            if (style.getSource(BIKE_MARKER_SOURCE_ID) == null) {
                style.addSource(GeoJsonSource(BIKE_MARKER_SOURCE_ID))
            }
            if (style.getLayer(BIKE_DOT_LAYER_ID) == null) {
                style.addLayer(
                    CircleLayer(BIKE_DOT_LAYER_ID, BIKE_MARKER_SOURCE_ID).withProperties(
                        PropertyFactory.circleRadius(6.5f),
                        PropertyFactory.circleColor(Color.BLACK),
                        PropertyFactory.circleStrokeWidth(2.0f),
                        PropertyFactory.circleStrokeColor(Color.WHITE)
                    )
                )
            }
        }
    }

    /**
     * Updates the highlighted fill and black dotted perimeter in real time.
     * Auto-closes visually once 3+ points exist so the region stays highlighted
     * throughout drawing and active monitoring.
     */
    fun updateGeofenceGeometry(
        style: Style,
        points: List<GeoPoint>
    ) {
        val fillSource = style.getSourceAs<GeoJsonSource>(FILL_SOURCE_ID)
        val lineSource = style.getSourceAs<GeoJsonSource>(LINE_SOURCE_ID) ?: return

        if (points.size < 2) {
            fillSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
            lineSource.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
            return
        }

        val geoPoints = points.map { Point.fromLngLat(it.longitude, it.latitude) }

        if (geoPoints.size >= 3) {
            val closedPoints = if (points.first().isSameCoordinate(points.last())) {
                geoPoints
            } else {
                geoPoints + geoPoints.first()
            }
            fillSource?.setGeoJson(
                Feature.fromGeometry(Polygon.fromLngLats(listOf(closedPoints)))
            )
            lineSource.setGeoJson(
                Feature.fromGeometry(LineString.fromLngLats(closedPoints))
            )
        } else {
            fillSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
            lineSource.setGeoJson(
                Feature.fromGeometry(LineString.fromLngLats(geoPoints))
            )
        }
    }

    fun updateBikeMarker(
        style: Style,
        lat: Double?,
        lng: Double?
    ) {
        val source = style.getSourceAs<GeoJsonSource>(BIKE_MARKER_SOURCE_ID) ?: return
        if (lat == null || lng == null) {
            source.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
            return
        }
        source.setGeoJson(Feature.fromGeometry(Point.fromLngLat(lng, lat)))
    }

    fun buildBounds(
        polygon: List<GeoPoint>,
        extraPoint: GeoPoint? = null
    ): LatLngBounds? {
        val all = buildList {
            addAll(polygon)
            if (extraPoint != null && extraPoint.isValid()) add(extraPoint)
        }
        if (all.size < 2) return null

        val builder = LatLngBounds.Builder()
        all.forEach { p ->
            builder.include(LatLng(p.latitude, p.longitude))
        }
        return try {
            builder.build()
        } catch (_: Exception) {
            null
        }
    }
}
