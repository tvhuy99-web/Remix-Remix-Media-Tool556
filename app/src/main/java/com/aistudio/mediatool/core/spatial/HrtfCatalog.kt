package com.aistudio.mediatool.core.spatial

/** Official public download locations; no third-party binary is bundled into the APK. */
internal object HrtfCatalog {
    const val CREDIT = "SADIE II — University of York AudioLab; Cal Armstrong, Lewis Thresh, Gavin Kearney"
    const val LICENSE = "Apache-2.0"
    const val LICENSE_URL = "https://www.apache.org/licenses/LICENSE-2.0"
    const val SOURCE_URL = "https://www.york.ac.uk/sadie-project/database.html"
    const val ARCHIVE_URL = "https://doi.org/10.5281/zenodo.12092466"
    const val PAPER_URL = "https://doi.org/10.3390/app8112029"
    const val BASE_URL = "https://sofacoustics.org/data/database/sadie/"
    data class Candidate(val code: String, val name: String, val approximateMiB: Int) {
        val filename get() = "${code}_48K_24bit_256tap_FIR_SOFA.sofa"
        val url get() = BASE_URL + filename
        val id get() = "sadie-ii-$code"
    }
    // A starter sample of measured dummy-head and human datasets, not an acoustically
    // optimized or pre-validated shortlist. Each download is independently probed.
    val candidates = listOf(
        Candidate("D1", "Neumann KU100", 35),
        Candidate("D2", "KEMAR", 35),
        Candidate("H4", "Người đo H4", 11),
        Candidate("H6", "Người đo H6", 11),
        Candidate("H8", "Người đo H8", 11),
        Candidate("H10", "Người đo H10", 9),
        Candidate("H12", "Người đo H12", 9),
        Candidate("H14", "Người đo H14", 9),
    )
}
