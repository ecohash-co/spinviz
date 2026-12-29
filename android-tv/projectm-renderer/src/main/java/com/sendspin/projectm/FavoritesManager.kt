package com.sendspin.projectm

import android.content.Context
import org.json.JSONArray
import java.io.File

class FavoritesManager(context: Context) {

    private val favoritesFile = File(context.filesDir, "favorites.json")
    private var favorites: MutableList<String> = loadFavorites()

    private fun loadFavorites(): MutableList<String> {
        if (!favoritesFile.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(favoritesFile.readText())
            (0 until arr.length()).map { arr.getString(it) }.toMutableList()
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    private fun saveFavorites() {
        val arr = JSONArray()
        favorites.forEach { arr.put(it) }
        favoritesFile.writeText(arr.toString())
    }

    fun isFavorite(presetPath: String): Boolean {
        val filename = File(presetPath).name
        return favorites.any { File(it).name == filename }
    }

    fun toggleFavorite(presetPath: String): Boolean {
        val filename = File(presetPath).name
        return if (isFavorite(presetPath)) {
            favorites = favorites.filter { File(it).name != filename }.toMutableList()
            saveFavorites()
            false
        } else {
            favorites.add(presetPath)
            saveFavorites()
            true
        }
    }

    fun getFavorites(): List<String> {
        return favorites.filter { File(it).exists() }
    }

    fun getFavoriteCount(): Int {
        return favorites.size
    }
}
