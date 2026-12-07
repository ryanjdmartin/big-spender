package com.publabs.bigspender.ui

import java.text.NumberFormat
import java.util.Locale

/** 123456 -> "$1,234.56" (CAD). */
fun formatCents(cents: Long): String =
    NumberFormat.getCurrencyInstance(Locale.CANADA).format(cents / 100.0)
