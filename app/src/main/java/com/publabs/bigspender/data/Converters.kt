package com.publabs.bigspender.data

import androidx.room.TypeConverter
import java.time.LocalDate

/** Room type converters. Enums need none: Room stores them by name. */
class Converters {
    @TypeConverter
    fun localDateToString(value: LocalDate?): String? = value?.toString()

    @TypeConverter
    fun stringToLocalDate(value: String?): LocalDate? = value?.let(LocalDate::parse)
}
