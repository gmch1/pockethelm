package com.gmch.codexremote.data;

import androidx.annotation.NonNull;
import androidx.room.Dao;
import androidx.room.Database;
import androidx.room.Entity;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.PrimaryKey;
import androidx.room.Query;
import androidx.room.RoomDatabase;
import androidx.room.Transaction;

/** Only encrypted, disposable reading windows. Drafts and unsettled sends are never evicted. */
@Database(entities = ConversationDatabase.Window.class, version = 1, exportSchema = false)
public abstract class ConversationDatabase extends RoomDatabase {
    @Entity(tableName = "windows")
    public static class Window {
        @PrimaryKey @NonNull public String scope;
        public long observed;
        @NonNull public byte[] ciphertext;

        public Window(@NonNull String scope, long observed, @NonNull byte[] ciphertext) {
            this.scope = scope;
            this.observed = observed;
            this.ciphertext = ciphertext;
        }
    }

    @Dao
    public abstract static class Windows {
        @Query("SELECT * FROM windows WHERE scope = :scope")
        public abstract Window read(String scope);

        @Query("SELECT observed FROM windows WHERE scope = :scope")
        abstract long timestamp(String scope);

        @Query("UPDATE windows SET observed = :now WHERE scope = :scope AND observed = :previous")
        abstract int touch(String scope, long previous, long now);

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        abstract void replace(Window window);

        @Query("DELETE FROM windows WHERE scope NOT IN (SELECT scope FROM windows ORDER BY observed DESC LIMIT 32)")
        abstract void trim();

        @Transaction
        public void save(Window window) {
            if (timestamp(window.scope) > window.observed) return;
            replace(window);
            trim();
        }
    }
    public abstract Windows windows();
}
