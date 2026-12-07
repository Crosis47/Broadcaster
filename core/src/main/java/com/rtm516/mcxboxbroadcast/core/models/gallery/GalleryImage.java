package com.rtm516.mcxboxbroadcast.core.models.gallery;

public record GalleryImage (
    String id,
    Boolean isFeatured,
    String lastModified,
    String takenTime,
    String url
) {}
