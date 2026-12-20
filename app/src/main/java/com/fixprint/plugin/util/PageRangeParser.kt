package com.fixprint.plugin.util

import com.fixprint.plugin.data.PageFilterOption

object PageRangeParser {

    fun parse(
        totalPages: Int,
        filter: PageFilterOption,
        rangeText: String,
        reverse: Boolean
    ): List<Int> {
        if (totalPages <= 0) return emptyList()
        val pages: List<Int> = when (filter) {
            PageFilterOption.ALL -> (1..totalPages).toList()
            PageFilterOption.ODD -> (1..totalPages).filter { it % 2 == 1 }
            PageFilterOption.EVEN -> (1..totalPages).filter { it % 2 == 0 }
            PageFilterOption.RANGE -> {
                val out = linkedSetOf<Int>()
                val parts = rangeText.split(",", ";", " ").map { it.trim() }.filter { it.isNotEmpty() }
                for (part in parts) {
                    if (part.contains("-")) {
                        val bounds = part.split("-").mapNotNull { it.trim().toIntOrNull() }
                        if (bounds.size == 2) {
                            val start = bounds[0].coerceIn(1, totalPages)
                            val end = bounds[1].coerceIn(1, totalPages)
                            if (start <= end) {
                                for (p in start..end) out.add(p)
                            } else {
                                for (p in start downTo end) out.add(p)
                            }
                        }
                    } else {
                        part.toIntOrNull()?.let { p ->
                            if (p in 1..totalPages) out.add(p)
                        }
                    }
                }
                if (out.isEmpty()) (1..totalPages).toList() else out.toList()
            }
        }
        return if (reverse) pages.reversed() else pages
    }
}
