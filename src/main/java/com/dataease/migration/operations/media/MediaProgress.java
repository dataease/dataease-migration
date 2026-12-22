package com.dataease.migration.operations.media;

/** Counts read from the stream or completed inspections. Zero total means the size is unknown. */
@FunctionalInterface
public interface MediaProgress {
    MediaProgress NONE = (stage, done, total, unit) -> {};
    void update(String stage, long done, long total, String unit);
}
