package com.joeblau.flashpaper

import com.joeblau.flashpaper.core.cloud.GoogleAuthRepository
import com.joeblau.flashpaper.core.model.FlashUser
import java.io.IOException

/**
 * Raised when onboarding's "Not Now" could not be saved for [uid]. It is an [IOException] so
 * onboarding keeps the profile sheet up and shows its retry error instead of advancing.
 */
internal class ProfileSetupSkipNotSavedException(uid: String) :
    IOException("Profile setup skip was not saved for $uid")

/**
 * Saves the onboarding profile skip for [user] so the root does not route back to
 * PROFILE_SETUP after onboarding. Throws when the session no longer belongs to [user].
 */
internal suspend fun persistOnboardingProfileSkip(
    authRepository: GoogleAuthRepository,
    user: FlashUser,
) {
    val saved = authRepository.updateCachedUser(user = user, markProfileSetupComplete = true)
    if (!saved) throw ProfileSetupSkipNotSavedException(user.uid)
}
