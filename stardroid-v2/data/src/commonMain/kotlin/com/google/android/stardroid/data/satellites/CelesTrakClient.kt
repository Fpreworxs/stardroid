/*
 * Copyright (c) 2026 Penterakt LLC.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.google.android.stardroid.data.satellites

import com.google.android.stardroid.astronomy.SpaceStations

/**
 * One request to CelesTrak: either a single object by NORAD catalog number, or a whole named GP
 * group. "Download only what you need" is part of the usage policy, so this stays a closed set of
 * what the app draws rather than a free-form query.
 *
 * Order matters: the repository stops at the first failed request, so the small, most-loved
 * objects come first and a failing multi-megabyte group fetch can't cost us the ISS.
 *
 * Only near-Earth groups belong here. [com.google.android.stardroid.astronomy.Sgp4] deliberately
 * rejects deep-space element sets (periods over 225 minutes: GPS, Galileo, geostationary), so
 * fetching them would only download rows the layer then skips.
 */
enum class SatelliteTarget(
    /** The single object asked for, or null when this target is a whole [group]. */
    val catalogNumber: Int? = null,
    /** A CelesTrak GP group name (`GROUP=` value), or null for a single object. */
    val group: String? = null,
) {
    /** The International Space Station. */
    ISS(catalogNumber = SpaceStations.ISS_NORAD_ID),

    /** Tiangong, catalogued under its Tianhe core module. */
    CSS(catalogNumber = SpaceStations.TIANGONG_NORAD_ID),

    /** CelesTrak's "100 (or so) brightest": the satellites a naked eye can actually pick out. */
    BRIGHTEST(group = "visual"),

    /** Every Starlink satellite, roughly ten thousand, including freshly launched "trains". */
    STARLINK(group = "starlink"),
    ;

    init {
        require((catalogNumber == null) != (group == null)) {
            "$name must name exactly one of a catalog number or a group"
        }
    }

    /** The query string for CelesTrak's gp.php, without the format. */
    val query: String get() = catalogNumber?.let { "CATNR=$it" } ?: "GROUP=$group"
}

/**
 * Fetches one object's orbital elements from CelesTrak, as OMM CSV (a header row and a data row).
 *
 * An interface with one method, so the circuit breaker and repository can be tested against a
 * fake without a socket. That testability is the whole reason a real HTTP client library was not
 * worth adding for a single ~0.5 KB GET per object every 12 hours.
 *
 * Each platform implements it over its own HTTP stack — [HttpUrlConnectionCelesTrakClient] on
 * Android; on iOS, URLSession once satellites ship there — rather than sharing a multiplatform
 * HTTP library that Android would then carry too (D127).
 */
fun interface CelesTrakClient {
    /**
     * One GET. Implementations must never retry internally — retry policy belongs to
     * [SatelliteFetchPolicy], and a library that helpfully retries is precisely what CelesTrak's
     * usage policy forbids.
     */
    fun fetch(target: SatelliteTarget): FetchOutcome
}
