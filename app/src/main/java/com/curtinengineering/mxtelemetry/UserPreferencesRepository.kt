package com.curtinengineering.mxtelemetry

import android.content.Context
import android.util.Log

data class UserProfile(
    val driverName: String = "ND2 Driver",
    val driverRatingScore: Float = 75.0f,
    val overallScore: Float = 75.0f,
    val lifetimeMiles: Float = 0.0f,
    val totalTrips: Int = 0
)

/**
 * Durable storage repository persisting user profile and Gran Turismo driver rating
 * across app updates, cache clears, and restarts with migration safety.
 */
class UserPreferencesRepository(context: Context) {
    private val prefs = context.getSharedPreferences("mxtelemetry_user_profile_v1", Context.MODE_PRIVATE)

    fun loadProfile(): UserProfile {
        return try {
            UserProfile(
                driverName = prefs.getString("driver_name", "ND2 Driver") ?: "ND2 Driver",
                driverRatingScore = prefs.getFloat("driver_rating_score", 75.0f),
                overallScore = prefs.getFloat("overall_score", 75.0f),
                lifetimeMiles = prefs.getFloat("lifetime_miles", 0.0f),
                totalTrips = prefs.getInt("total_trips", 0)
            )
        } catch (e: Exception) {
            Log.e("OBD_RAW", "Error loading persistent user profile: ${e.message}", e)
            UserProfile()
        }
    }

    fun saveProfile(profile: UserProfile) {
        try {
            prefs.edit()
                .putString("driver_name", profile.driverName)
                .putFloat("driver_rating_score", profile.driverRatingScore)
                .putFloat("overall_score", profile.overallScore)
                .putFloat("lifetime_miles", profile.lifetimeMiles)
                .putInt("total_trips", profile.totalTrips)
                .apply()
        } catch (e: Exception) {
            Log.e("OBD_RAW", "Error saving user profile: ${e.message}", e)
        }
    }
}
