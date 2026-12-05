package dev.behradhz.meowzix.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_23_24 = object : Migration(23, 24) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE audio_feature_vectors ADD COLUMN sourceRevision TEXT")
        db.execSQL("ALTER TABLE audio_feature_vectors ADD COLUMN sourceVerifiedAtEpochMs INTEGER")
        db.execSQL("ALTER TABLE audio_feature_vectors ADD COLUMN retryAtEpochMs INTEGER")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_audio_feature_vectors_sourceContentHash_extractorName_extractorVersion_schemaVersion ON audio_feature_vectors (sourceContentHash, extractorName, extractorVersion, schemaVersion)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_tracks_hidden_createdAtEpochMs_id ON tracks (hidden, createdAtEpochMs, id)")
    }
}
