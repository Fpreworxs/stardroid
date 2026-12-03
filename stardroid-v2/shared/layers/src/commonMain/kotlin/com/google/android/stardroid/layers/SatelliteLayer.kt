/*
 * Copyright (c) 2026 Penterakt LLC.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.google.android.stardroid.layers

import com.google.android.stardroid.astronomy.Precession
import com.google.android.stardroid.astronomy.SatelliteEphemeris
import com.google.android.stardroid.astronomy.SatelliteMagnitude
import com.google.android.stardroid.astronomy.Sgp4
import com.google.android.stardroid.astronomy.SpaceStations
import com.google.android.stardroid.astronomy.Tle
import com.google.android.stardroid.data.satellites.ElementFreshness
import com.google.android.stardroid.data.satellites.SatelliteElements
import com.google.android.stardroid.math.LatLong
import com.google.android.stardroid.math.Matrix3
import com.google.android.stardroid.math.Vector3
import com.google.android.stardroid.render.api.LabelPrimitive
import com.google.android.stardroid.render.api.LabelSize
import com.google.android.stardroid.render.api.LabelStyle
import com.google.android.stardroid.render.api.LayerId
import com.google.android.stardroid.render.api.LayerScene
import com.google.android.stardroid.render.api.PointAppearance
import com.google.android.stardroid.render.api.PointPrimitive
import com.google.android.stardroid.render.api.Rgba
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Satellites in their true sky positions, moving in real time (D92 phase 4, extended to fleets).
 *
 * Three tiers, drawn differently because they are seen differently:
 *
 * - **Stations** (ISS, Tiangong): star-white marker, fading trail and label, always drawn —
 *   even below the horizon — because they are what people come to find.
 * - **Bright satellites** (CelesTrak's `visual` group): a smaller white marker and a minor label,
 *   above the horizon only. Dimmed while in the Earth's shadow, since then they are not there to
 *   see.
 * - **Fleet** (Starlink, ~10,000 objects): tiny pale-blue dots, no labels, above the horizon only,
 *   dimmed in shadow. Labels on thousands of "STARLINK-1234"s would bury the sky.
 *
 * **Cost.** The original layer rebuilt an [Sgp4] for every object on every frame, which was free
 * for two objects and is not for ten thousand. Propagators are now built once per element set
 * ([Prepared]), the observer, Sun and precession matrix once per frame, and the fleet — the only
 * tier where cost matters — is re-propagated at most every [FLEET_REFRESH] of sky time and reused
 * in between. Below-horizon objects are dropped before any further work, which leaves only the
 * few hundred Starlinks actually over the observer for the renderer.
 *
 * **The resubmit gate.** As before: the layer samples on its own fixed [REFRESH_INTERVAL] of the
 * wall clock in real time, rather than `SolarSystemLayer`'s movement threshold, which at the
 * ISS's ~4° per minute would fire several times a second.
 *
 * **Depth 55** — in front of the solar system (60), behind the horizon.
 */
class SatelliteLayer(
    private val elements: Flow<SatelliteElements>,
    private val clock: Flow<Instant>,
    private val location: Flow<LatLong>,
    private val realTime: Flow<Boolean> = flowOf(false),
    private val wallNow: () -> Instant = { Clock.System.now() },
    private val mapContext: CoroutineContext = Dispatchers.Default,
) : SkyLayer {
    override val id = LAYER_ID
    override val depth = DEPTH
    override val parameters = PARAMETERS

    /**
     * Propagators for the current element set. Written and read only from the scene flow's
     * single collector; a second collector would at worst rebuild it, never see half of one.
     */
    private var prepared: Prepared? = null

    /** The last fleet propagation, reused until the sky time or observer moves on. */
    private var fleetCache: FleetCache? = null

    private fun times(): Flow<Instant> =
        realTime.distinctUntilChanged().flatMapLatest { live ->
            if (live) {
                flow {
                    while (true) {
                        emit(wallNow())
                        delay(REFRESH_INTERVAL)
                    }
                }
            } else {
                clock
            }
        }

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    override fun scenes(): Flow<LayerScene> {
        val data = combine(elements, times(), location, ::Triple)
        return data
            .sample(REFRESH_INTERVAL)
            .onStart { emit(data.first()) }
            .map { (current, time, observer) -> buildScene(current, time, observer) }
            .flowOn(mapContext)
    }

    internal fun buildScene(
        current: SatelliteElements,
        time: Instant,
        observer: LatLong,
    ): LayerScene {
        // Nothing cached means nothing to draw. The app says so with the empty-state card rather
        // than here — an empty scene is the honest render of "we have no orbits".
        if (current.freshness == ElementFreshness.ABSENT) return LayerScene(depth = depth)

        val sats = prepare(current)
        val frame = Frame.at(time, observer)
        val points = mutableListOf<PointPrimitive>()
        val labels = mutableListOf<LabelPrimitive>()

        val stationHeads = mutableListOf<Vector3>()
        for (sat in sats.stations) {
            val track = trackFor(sat.sgp4, time, observer) ?: continue
            stationHeads += track.head
            // Trail first so the head draws over it.
            track.trail.forEachIndexed { index, position ->
                val fade = (index + 1).toDouble() / (track.trail.size + 1)
                val faded = STATION_COLOR.withAlpha(fade * TRAIL_MAX_ALPHA)
                points += PointPrimitive(position, PointAppearance.Fixed(faded, TRAIL_SIZE_DP))
            }
            points +=
                PointPrimitive(track.head, PointAppearance.Fixed(STATION_COLOR, STATION_SIZE_DP))
            labels += label(track.head, sat.tle, SkyColors.SKY_LABEL, LabelSize.STANDARD, 50)
        }

        for (sat in sats.bright) {
            val view = frame.view(sat.sgp4, time) ?: continue
            // A module or docked vehicle sharing a station's elements would stack on its pixel.
            if (stationHeads.any { (it dot view.direction) > COLOCATED_COS }) continue
            val color = if (view.lit) BRIGHT_COLOR else BRIGHT_COLOR.withAlpha(SHADOW_ALPHA)
            points += PointPrimitive(view.direction, PointAppearance.Fixed(color, BRIGHT_SIZE_DP))
            val labelColor =
                if (view.lit) SkyColors.SKY_LABEL else SkyColors.SKY_LABEL.withAlpha(SHADOW_ALPHA)
            labels += label(view.direction, sat.tle, labelColor, LabelSize.MINOR, 30)
        }

        points += fleetPoints(sats, frame, time, observer)
        return LayerScene(depth = depth, points = points, labels = labels)
    }

    private fun label(
        pos: Vector3,
        tle: Tle,
        color: Rgba,
        size: LabelSize,
        priority: Int,
    ) = LabelPrimitive(
        pos = pos,
        text = tle.name.ifEmpty { "#${tle.noradId}" },
        style = LabelStyle(size, color, offsetDp = STATION_SIZE_DP / 2 + 2.0),
        priority = priority,
        magnitudeForThresholding = null,
    )

    private fun fleetPoints(
        sats: Prepared,
        frame: Frame,
        time: Instant,
        observer: LatLong,
    ): List<PointPrimitive> {
        val cached = fleetCache
        if (cached != null &&
            cached.source === sats &&
            cached.observer == observer &&
            abs((time - cached.time).inWholeMilliseconds) < FLEET_REFRESH.inWholeMilliseconds
        ) {
            return cached.points
        }
        val points =
            sats.fleet.mapNotNull { sat ->
                val view = frame.view(sat.sgp4, time) ?: return@mapNotNull null
                val appearance = if (view.lit) FLEET_LIT else FLEET_SHADOW
                PointPrimitive(view.direction, appearance)
            }
        fleetCache = FleetCache(sats, time, observer, points)
        return points
    }

    /** Sorts the element sets into tiers and builds each one's propagator, once per element set. */
    private fun prepare(current: SatelliteElements): Prepared {
        prepared?.let { if (it.source === current) return it }
        val stations = mutableListOf<Sat>()
        val bright = mutableListOf<Sat>()
        val fleet = mutableListOf<Sat>()
        // The ISS is in the `visual` group as well as fetched on its own.
        for (tle in current.tles.distinctBy { it.noradId }) {
            val tier = tierOf(tle) ?: continue
            // Null for decayed, corrupt or deep-space element sets: a per-object absence.
            val sgp4 = runCatching { Sgp4(tle) }.getOrNull() ?: continue
            val bucket =
                when (tier) {
                    Tier.STATION -> stations
                    Tier.BRIGHT -> bright
                    Tier.FLEET -> fleet
                }
            bucket.add(Sat(tle, sgp4))
        }
        return Prepared(current, stations, bright, fleet).also { prepared = it }
    }

    /**
     * Where a station is now, plus where it just was.
     *
     * Returns null when SGP4 declines to propagate — a decayed or corrupt element set — which is a
     * per-satellite absence rather than a reason to drop the whole scene.
     */
    private fun trackFor(
        sgp4: Sgp4,
        time: Instant,
        observer: LatLong,
    ): Track? {
        val head = positionAt(sgp4, time, observer) ?: return null
        val trail =
            (1..TRAIL_POINTS).mapNotNull { step ->
                positionAt(sgp4, time - TRAIL_STEP * step.toDouble(), observer)
            }
        // Oldest first, so the fade index runs from faintest to brightest.
        return Track(head, trail.reversed())
    }

    private fun positionAt(
        sgp4: Sgp4,
        time: Instant,
        observer: LatLong,
    ): Vector3? {
        val state = sgp4.propagateAt(time) ?: return null
        // J2000, because that is the frame the catalog and everything else on the map is drawn in.
        return SatelliteEphemeris
            .topocentricJ2000(state, time, observer)
            .raDec
            .toGeocentricVector()
    }

    /**
     * Everything about "now, from here" that is the same for every satellite: computed once per
     * frame rather than ten thousand times.
     */
    private class Frame(
        val observerTeme: Vector3,
        /** The local vertical, close enough: geocentric rather than geodetic, under 0.2° off. */
        val up: Vector3,
        val sunDirectionTeme: Vector3,
        val toJ2000: Matrix3,
    ) {
        /** The satellite's J2000 direction and whether it is sunlit, or null if below the horizon. */
        fun view(
            sgp4: Sgp4,
            time: Instant,
        ): View? {
            val state = sgp4.propagateAt(time) ?: return null
            val offset = state.positionKm - observerTeme
            if ((offset dot up) <= 0.0) return null
            return View(
                direction = toJ2000 * offset.normalized(),
                lit = SatelliteMagnitude.isSunlit(state.positionKm, sunDirectionTeme),
            )
        }

        companion object {
            fun at(
                time: Instant,
                observer: LatLong,
            ): Frame {
                val observerTeme = SatelliteEphemeris.observerPositionTeme(time, observer)
                return Frame(
                    observerTeme = observerTeme,
                    up = observerTeme.normalized(),
                    sunDirectionTeme = SatelliteMagnitude.sunDirectionTeme(time),
                    toJ2000 = Precession.j2000FromDate(time),
                )
            }
        }
    }

    private class View(val direction: Vector3, val lit: Boolean)

    private class Sat(val tle: Tle, val sgp4: Sgp4)

    private class Prepared(
        val source: SatelliteElements,
        val stations: List<Sat>,
        val bright: List<Sat>,
        val fleet: List<Sat>,
    )

    private class FleetCache(
        val source: Prepared,
        val time: Instant,
        val observer: LatLong,
        val points: List<PointPrimitive>,
    )

    private data class Track(val head: Vector3, val trail: List<Vector3>)

    private enum class Tier { STATION, BRIGHT, FLEET }

    companion object {
        val LAYER_ID = LayerId("computed/satellites")

        /**
         * Declared once here and read by the layer's own callers (D91).
         *
         * `pass_alerts` is the codebase's first [LayerParameter.Toggle]. It lives with the layer
         * rather than in Settings because a notification about satellites belongs where you engage
         * with satellites — and because turning the layer on to *look* is not the same act as
         * asking to be interrupted.
         */
        val PARAMETERS = listOf(LayerParameter.PASS_ALERTS_PARAMETER)

        /**
         * The space stations: drawn with trails and full labels, and the only objects pass
         * prediction and alerts consider.
         */
        val TRACKED_NORAD_IDS = setOf(ISS_NORAD_ID, TIANGONG_NORAD_ID)

        /** The International Space Station (ZARYA is the core module the catalog names it by). */
        const val ISS_NORAD_ID = SpaceStations.ISS_NORAD_ID

        /** Tiangong, catalogued under its Tianhe core module. */
        const val TIANGONG_NORAD_ID = SpaceStations.TIANGONG_NORAD_ID

        /**
         * Whether an object is worth a tap target and a search entry: stations and bright
         * satellites, but not the anonymous fleet, debris or rocket bodies.
         */
        fun isNamedTarget(tle: Tle): Boolean {
            val tier = tierOf(tle)
            return tier == Tier.STATION || tier == Tier.BRIGHT
        }

        private fun tierOf(tle: Tle): Tier? {
            val name = tle.name.uppercase()
            return when {
                tle.noradId in TRACKED_NORAD_IDS -> Tier.STATION
                // Upper stages and fragments: real objects, but not what anyone is looking for.
                " DEB" in name || "R/B" in name -> null
                name.startsWith("STARLINK") -> Tier.FLEET
                else -> Tier.BRIGHT
            }
        }

        /** In front of the solar system (60), behind the horizon. */
        private const val DEPTH = 55

        /** The scene rebuild cadence — see the class doc's resubmit-gate note. */
        private val REFRESH_INTERVAL = 200.milliseconds

        /**
         * How much sky time may pass before the fleet is re-propagated. A Starlink overhead moves
         * under a degree in this time; ten thousand propagations every frame would not be worth
         * that difference in battery.
         */
        private val FLEET_REFRESH = 1.seconds

        /** Star-white: the ISS looks like a fast steady star; motion is the distinguishing cue. */
        private val STATION_COLOR = Rgba.WHITE
        private val BRIGHT_COLOR = Rgba.WHITE

        /** Pale blue so a sky full of Starlinks reads as one family, distinct from stars. */
        private val FLEET_COLOR = Rgba(0.70f, 0.82f, 1.0f, 0.9f)

        private const val STATION_SIZE_DP = 5.0
        private const val BRIGHT_SIZE_DP = 3.5
        private const val FLEET_SIZE_DP = 2.5
        private const val TRAIL_SIZE_DP = 3.0

        /** In the Earth's shadow: still placed, so you can see it coming, but plainly not lit. */
        private const val SHADOW_ALPHA = 0.3

        private val FLEET_LIT = PointAppearance.Fixed(FLEET_COLOR, FLEET_SIZE_DP)
        private val FLEET_SHADOW =
            PointAppearance.Fixed(FLEET_COLOR.withAlpha(0.2), FLEET_SIZE_DP - 0.5)

        /** Two directions closer than ~0.2° are one object on screen. */
        private val COLOCATED_COS = cos(0.2 * kotlin.math.PI / 180.0)

        /** ~20 seconds of travel: long enough to read as motion, short enough not to clutter. */
        private const val TRAIL_POINTS = 4
        private val TRAIL_STEP = 5.seconds

        /** The brightest trail point stays clearly below the head, so the direction reads. */
        private const val TRAIL_MAX_ALPHA = 0.5
    }
}

private fun Rgba.withAlpha(alpha: Double): Rgba = Rgba(r, g, b, alpha.toFloat())
