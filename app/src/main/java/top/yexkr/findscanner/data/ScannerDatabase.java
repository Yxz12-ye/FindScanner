package top.yexkr.findscanner.data;

import androidx.room.Database;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;
import androidx.annotation.NonNull;

// Java entities use the standard annotation processor, avoiding a Kotlin/KSP version dependency.
@Database(entities = {SampleEntity.class, InferenceEntity.class}, version = 2, exportSchema = true)
public abstract class ScannerDatabase extends RoomDatabase {
    public static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE samples ADD COLUMN acknowledgement TEXT");
        }
    };
    public abstract ScannerDao dao();
}
