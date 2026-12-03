package com.agendagps.app

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "events")
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val description: String,
    val place: String,
    val eventTime: Long,
    val latitude: Double?,
    val longitude: Double?
)
