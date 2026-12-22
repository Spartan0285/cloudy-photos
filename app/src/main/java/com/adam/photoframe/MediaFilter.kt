package com.adam.photoframe

/** Library / album filter: show everything, only photos, or only videos. */
enum class MediaFilter(val label: String) {
    ALL("All Items"), PHOTOS("Photos"), VIDEOS("Videos")
}
