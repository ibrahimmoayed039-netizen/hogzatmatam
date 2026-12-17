package com.example.queue

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.util.Calendar

enum class Status { WAITING, CALLED, SEATED, CANCELLED }

@Entity
data class Ticket(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val number: Int, val phone: String, val people: Int, val family: Boolean,
    val status: Status = Status.WAITING,
    val createdAt: Long = System.currentTimeMillis(),
    val calledAt: Long? = null,
    @ColumnInfo(defaultValue = "") val name: String = "",
    @ColumnInfo(defaultValue = "") val editCode: String = ""
)

@Dao
interface TicketDao {
    @Query("SELECT * FROM Ticket WHERE status IN ('WAITING','CALLED') ORDER BY createdAt")
    fun active(): Flow<List<Ticket>>
    @Query("SELECT COALESCE(MAX(number),0) FROM Ticket WHERE createdAt >= :since")
    suspend fun lastNumber(since: Long): Int
    @Query("SELECT * FROM Ticket WHERE createdAt >= :since")
    fun since(since: Long): Flow<List<Ticket>>
    @Query("SELECT * FROM Ticket") suspend fun all(): List<Ticket>
    @Query("SELECT * FROM Ticket WHERE id = :id") suspend fun byId(id: Long): Ticket?
    @Query("DELETE FROM Ticket") suspend fun clear()
    @Insert suspend fun insert(t: Ticket): Long
    @Update suspend fun update(t: Ticket)

    // رقم الدور يبدأ من 1 كل يوم
    @Transaction
    suspend fun register(phone: String, people: Int, family: Boolean, name: String): Ticket {
        val today = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val t = Ticket(number = lastNumber(today) + 1, phone = phone, people = people, family = family, name = name,
            editCode = (1000..9999).random().toString())
        return t.copy(id = insert(t))
    }
}

@Database(entities = [Ticket::class], version = 3, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): TicketDao
    companion object {
        @Volatile private var db: AppDb? = null
        fun get(c: Context) = db ?: synchronized(this) {
            db ?: Room.databaseBuilder(c.applicationContext, AppDb::class.java, "queue.db")
                .addMigrations(object : Migration(1, 2) {
                    override fun migrate(db: SupportSQLiteDatabase) =
                        db.execSQL("ALTER TABLE Ticket ADD COLUMN name TEXT NOT NULL DEFAULT ''")
                }, object : Migration(2, 3) {
                    override fun migrate(db: SupportSQLiteDatabase) =
                        db.execSQL("ALTER TABLE Ticket ADD COLUMN editCode TEXT NOT NULL DEFAULT ''")
                }).build().also { db = it }
        }
    }
}
