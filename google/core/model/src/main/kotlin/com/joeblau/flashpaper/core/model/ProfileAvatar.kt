package com.joeblau.flashpaper.core.model

/**
 * Image cache key (memory and disk) for a profile avatar.
 *
 * A replaced local avatar is written to the same `avatars/<uid>.jpg` path, and image loaders key
 * file models by path alone, so the key includes the profile revision ([FlashUser.updatedAtEpochMs]).
 * Every surface that shows the user's own avatar must load it with this key.
 */
fun profileAvatarCacheKey(user: FlashUser): String =
    "${user.uid}:${user.updatedAtEpochMs}:${user.localAvatarPath.orEmpty()}:${user.avatarUrl.orEmpty()}"
