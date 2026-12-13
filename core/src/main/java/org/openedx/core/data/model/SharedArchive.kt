package org.openedx.core.data.model

import com.google.gson.annotations.SerializedName

/**
 * A shared archive of the blocks response: the platform's files that the course's offline pages load. Gson leaves
 * a missing field null, so the fields that name a file are nullable and an entry without them is refused.
 */
data class SharedArchive(
    @SerializedName("id")
    val id: String?,
    @SerializedName("file_url")
    val fileUrl: String?,
    @SerializedName("file_size")
    val fileSize: Long,
)
