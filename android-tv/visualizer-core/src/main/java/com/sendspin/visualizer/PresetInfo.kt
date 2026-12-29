package com.sendspin.visualizer

data class PresetInfo(
    val name: String,
    val index: Int,
    val total: Int,
    /** Stable preset identity (source path / catalog entry id); empty when unknown. */
    val id: String = "",
)
