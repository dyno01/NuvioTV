package com.nuvio.tv.core.lumora

data class FavouriteShelfOrder(val first: List<String>, val second: List<String>) {
    fun reconcile(keys: List<String>): FavouriteShelfOrder {
        val available = keys.distinct()
        if (first.isEmpty() && second.isEmpty()) {
            val split = (available.size + 1) / 2
            return FavouriteShelfOrder(available.take(split), available.drop(split))
        }
        val a = first.distinct().filter { it in available }
        val b = second.distinct().filter { it in available && it !in a }
        return FavouriteShelfOrder(a, b + available.filterNot { it in a || it in b })
    }
    fun move(key: String, delta: Int): FavouriteShelfOrder {
        fun shift(row: List<String>): List<String> {
            val from = row.indexOf(key)
            if (from < 0) return row
            val to = (from + delta).coerceIn(row.indices)
            return row.toMutableList().apply { removeAt(from); add(to, key) }
        }
        return FavouriteShelfOrder(shift(first), shift(second))
    }
    fun transfer(key: String): FavouriteShelfOrder = when (key) {
        in first -> FavouriteShelfOrder(first - key, second + key)
        in second -> FavouriteShelfOrder(first + key, second - key)
        else -> this
    }
}
