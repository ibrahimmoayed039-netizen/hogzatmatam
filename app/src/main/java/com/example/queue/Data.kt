package com.example.queue

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.util.Calendar

enum class Status { WAITING, CALLED, SEATED, CANCELLED, RESERVED }

// بداية اليوم الحالي (رقم الدور يبدأ من 1 كل يوم)
fun startOfDay(): Long = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

@Entity
data class Ticket(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val number: Int, val phone: String, val people: Int, val family: Boolean,
    val status: Status = Status.WAITING,
    val createdAt: Long = System.currentTimeMillis(),
    val calledAt: Long? = null,
    @ColumnInfo(defaultValue = "") val name: String = "",
    @ColumnInfo(defaultValue = "") val editCode: String = "",
    // وقت الحجز (0 = ليس حجزاً). الحجز يبقى RESERVED بلا رقم حتى يحين وقته، ثم يظهر أول الطابور
    @ColumnInfo(defaultValue = "0") val reservedFor: Long = 0
)

@Dao
interface TicketDao {
    @Query("SELECT * FROM Ticket WHERE status IN ('WAITING','CALLED') ORDER BY (reservedFor = 0), reservedFor, createdAt")
    fun active(): Flow<List<Ticket>>
    @Query("SELECT COALESCE(MAX(number),0) FROM Ticket WHERE createdAt >= :since")
    suspend fun lastNumber(since: Long): Int
    @Query("SELECT * FROM Ticket WHERE status = 'RESERVED' ORDER BY reservedFor")
    fun reserved(): Flow<List<Ticket>>
    @Query("SELECT * FROM Ticket WHERE status = 'RESERVED' AND reservedFor <= :now ORDER BY reservedFor")
    suspend fun due(now: Long): List<Ticket>
    @Query("SELECT * FROM Ticket WHERE createdAt >= :since AND status != 'RESERVED'")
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
        val t = Ticket(number = lastNumber(today) + 1, phone = phone, people = people, family = family, name = name)
        return t.copy(id = insert(t))
    }

    // حجز بوقت محدد: بلا رقم دور حتى يحين الوقت
    @Transaction
    suspend fun reserve(phone: String, people: Int, family: Boolean, name: String, at: Long): Ticket {
        val t = Ticket(number = 0, phone = phone, people = people, family = family,
            status = Status.RESERVED, name = name, reservedFor = at)
        return t.copy(id = insert(t))
    }

    // يحوّل الحجز إلى دور فعلي برقم جديد، ويبقى أول الطابور لأن reservedFor > 0
    @Transaction
    suspend fun activate(id: Long) {
        val t = byId(id) ?: return
        if (t.status != Status.RESERVED) return
        update(t.copy(status = Status.WAITING, number = lastNumber(startOfDay()) + 1,
            createdAt = System.currentTimeMillis()))
    }

    @Transaction
    suspend fun activateDue(now: Long) = due(now).forEach { activate(it.id) }
}

@Database(entities = [Ticket::class], version = 4, exportSchema = false)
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
                }, object : Migration(3, 4) {
                    override fun migrate(db: SupportSQLiteDatabase) =
                        db.execSQL("ALTER TABLE Ticket ADD COLUMN reservedFor INTEGER NOT NULL DEFAULT 0")
                }).build().also { db = it }
        }
    }
}
