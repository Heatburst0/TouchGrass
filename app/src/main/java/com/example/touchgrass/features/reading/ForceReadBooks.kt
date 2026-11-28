package com.example.touchgrass.features.reading

import com.example.touchgrass.core.data.db.BookEntity
import com.example.touchgrass.core.discipline.LockWindow
import com.example.touchgrass.core.discipline.WeeklyPlan
import com.example.touchgrass.core.discipline.forDay

fun chooseForceReadBook(chosen: BookEntity?, latestPdf: BookEntity?): BookEntity? =
    chosen?.takeIf { it.type == BookEntity.TYPE_PDF }
        ?: latestPdf?.takeIf { it.type == BookEntity.TYPE_PDF }

/** Preserve force read on every upcoming day protected by the active lock. */
fun canRemoveBook(book: BookEntity, books: List<BookEntity>, plan: WeeklyPlan, window: LockWindow): Boolean =
    book.type != BookEntity.TYPE_PDF ||
        books.any { it.id != book.id && it.type == BookEntity.TYPE_PDF } ||
        !window.locked || window.coveredDays.none { plan.forDay(it).forceReadEnabled }
