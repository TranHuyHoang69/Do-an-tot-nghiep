package com.example.moneymatev2.data.repository

import android.app.Application
import androidx.room.Room
import com.example.moneymatev2.data.local.AppDatabase
import com.example.moneymatev2.data.local.entity.BudgetEntity
import com.example.moneymatev2.data.local.entity.CategoryEntity
import com.example.moneymatev2.data.local.entity.PendingOperation
import com.example.moneymatev2.data.local.entity.SyncStatus
import com.example.moneymatev2.data.local.entity.TransactionEntity
import com.example.moneymatev2.data.local.entity.TransactionType
import com.example.moneymatev2.data.remote.sync.AuthSessionVersion
import com.example.moneymatev2.data.remote.sync.PendingUploadRunner
import com.example.moneymatev2.data.remote.sync.SyncSessionGuard
import com.example.moneymatev2.data.remote.sync.SyncTrigger
import com.example.moneymatev2.domain.repository.AuthRepository
import com.example.moneymatev2.domain.repository.CategoryRepository
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Calendar

/** Reproduces category deletion decisions with real Room queries, never a user database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CategoryBudgetDependencyAuditTest {
    private lateinit var db: AppDatabase
    private lateinit var categories: CategoryRepositoryImpl
    private lateinit var budgets: BudgetRepositoryImpl
    private val auth = mock(AuthRepository::class.java)
    private val trigger = mock(SyncTrigger::class.java)
    private val firestore = mock(FirebaseFirestore::class.java)

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        `when`(auth.getCurrentUserId()).thenReturn("audit-user")
        val runner = PendingUploadRunner(db, SyncSessionGuard(auth, AuthSessionVersion()))
        categories = CategoryRepositoryImpl(db.categoryDao(), firestore, trigger, runner, db)
        budgets = BudgetRepositoryImpl(db.budgetDao(), db.transactionDao(), db.categoryDao(),
            firestore, trigger, runner, db.budgetConflictDao())
        db.categoryDao().insertCategory(category("source"))
        db.categoryDao().insertCategory(category("replacement"))
    }

    @After fun tearDown() { db.close() }

    private fun category(id: String) = CategoryEntity(id, null, "audit-user", id,
        TransactionType.EXPENSE, "ic_food", "#123456", false,
        syncStatus = SyncStatus.SYNCED, pendingOperation = PendingOperation.NONE,
        createdAt = 1, updatedAt = 1)

    private fun month(offset: Int = 0) = Calendar.getInstance().apply { add(Calendar.MONTH, offset) }

    private fun budget(id: String, offset: Int, archived: Boolean = false): BudgetEntity {
        val date = month(offset)
        return BudgetEntity(id, "audit-user", "source", 100_000, "VND",
            date.get(Calendar.MONTH) + 1, date.get(Calendar.YEAR), archived,
            SyncStatus.SYNCED, PendingOperation.NONE, createdAt = 1, updatedAt = 1)
    }

    private suspend fun usage() = categories.getDeletionUsage("audit-user", "source")
    private suspend fun tryArchive(replacementId: String? = null) =
        categories.archiveWithReplacement("audit-user", "source", replacementId)

    @Test fun noBudgetDoesNotBlockCategoryArchive() = runBlocking {
        assertEquals(0, db.budgetDao().countActiveByCategory("audit-user", "source"))
        assertFalse(usage().hasActiveBudget)
        assertEquals(CategoryRepository.ArchiveResult.ARCHIVED, tryArchive())
        assertTrue(db.categoryDao().getCategoryByLocalIdOnce("audit-user", "source")!!.isArchived)
    }

    @Test fun currentMonthBudgetBlocksArchive() = runBlocking {
        db.budgetDao().insertBudget(budget("current", 0))
        assertEquals(1, db.budgetDao().countActiveByCategory("audit-user", "source"))
        assertTrue(usage().hasActiveBudget)
        assertEquals(CategoryRepository.ArchiveResult.IN_USE, tryArchive())
    }

    @Test fun deletingOnlyCurrentMonthBudgetUnblocksImmediatelyWithoutCloudAck() = runBlocking {
        db.budgetDao().insertBudget(budget("current", 0))
        budgets.deleteBudget("audit-user", "source", "current")
        val row = db.budgetDao().getRowForCloudMerge("current")!!
        assertTrue(row.isArchived)
        assertEquals(PendingOperation.UPDATE, row.pendingOperation)
        assertEquals(0, db.budgetDao().countActiveByCategory("audit-user", "source"))
        assertTrue(budgets.getBudgetForMonth("audit-user", month().get(Calendar.MONTH) + 1,
            month().get(Calendar.YEAR)).first().isEmpty())
        assertFalse(usage().hasActiveBudget) // direct Room read after suspend delete returns
        assertEquals(CategoryRepository.ArchiveResult.ARCHIVED, tryArchive())
        verifyNoInteractions(firestore)
    }

    @Test fun previousMonthBudgetAloneStillBlocksArchive() = runBlocking {
        db.budgetDao().insertBudget(budget("previous", -1))
        assertEquals("previous", budgets.getBudgetForMonth("audit-user", month().get(Calendar.MONTH) + 1,
            month().get(Calendar.YEAR)).first().single().id) // inherited into current view
        assertTrue(usage().hasActiveBudget)
        assertEquals(CategoryRepository.ArchiveResult.IN_USE, tryArchive())
    }

    @Test fun deletingCurrentMonthLeavesPreviousMonthBlockingAlthoughCurrentViewIsEmpty() = runBlocking {
        db.budgetDao().insertBudget(budget("two-months-ago", -2))
        db.budgetDao().insertBudget(budget("previous", -1))
        db.budgetDao().insertBudget(budget("current", 0))
        budgets.deleteBudget("audit-user", "source", "current")
        assertTrue(db.budgetDao().getRowForCloudMerge("current")!!.isArchived)
        assertFalse(db.budgetDao().getRowForCloudMerge("previous")!!.isArchived)
        assertFalse(db.budgetDao().getRowForCloudMerge("two-months-ago")!!.isArchived)
        assertTrue(budgets.getBudgetForMonth("audit-user", month().get(Calendar.MONTH) + 1,
            month().get(Calendar.YEAR)).first().isEmpty())
        assertEquals(2, db.budgetDao().countActiveByCategory("audit-user", "source"))
        assertTrue(usage().hasActiveBudget)
        assertEquals(CategoryRepository.ArchiveResult.IN_USE, tryArchive())
        assertFalse(db.categoryDao().getCategoryByLocalIdOnce("audit-user", "source")!!.isArchived)
    }

    @Test fun deletingInheritedBudgetCreatesCurrentTombstoneButKeepsHistoricalReference() = runBlocking {
        db.budgetDao().insertBudget(budget("previous", -1))
        budgets.deleteBudget("audit-user", "source", "previous")
        val current = month()
        val tombstone = db.budgetDao().getBudgetRowForExactMonth("audit-user", "source",
            current.get(Calendar.YEAR), current.get(Calendar.MONTH) + 1)!!
        assertTrue(tombstone.isArchived)
        assertEquals(PendingOperation.CREATE, tombstone.pendingOperation)
        assertFalse(db.budgetDao().getRowForCloudMerge("previous")!!.isArchived)
        assertTrue(budgets.getBudgetForMonth("audit-user", current.get(Calendar.MONTH) + 1,
            current.get(Calendar.YEAR)).first().isEmpty())
        assertTrue(usage().hasActiveBudget)
        assertEquals(CategoryRepository.ArchiveResult.IN_USE, tryArchive())
        verifyNoInteractions(firestore)
    }

    @Test fun archivedHistoricalBudgetDoesNotBlockArchive() = runBlocking {
        db.budgetDao().insertBudget(budget("previous", -1, archived = true))
        assertEquals(0, db.budgetDao().countActiveByCategory("audit-user", "source"))
        assertFalse(usage().hasActiveBudget)
        assertEquals(CategoryRepository.ArchiveResult.ARCHIVED, tryArchive())
    }

    @Test fun transactionStillRequiresReplacementAfterBudgetIsRemoved() = runBlocking {
        db.transactionDao().insertTransaction(TransactionEntity("tx", "audit-user",
            TransactionType.EXPENSE, 100, "VND", "source", null,
            SyncStatus.SYNCED, PendingOperation.NONE, createdAt = 1, updatedAt = 1))
        db.budgetDao().insertBudget(budget("current", 0))
        budgets.deleteBudget("audit-user", "source", "current")
        assertFalse(usage().hasActiveBudget)
        assertEquals(1, usage().transactionCount)
        assertEquals(CategoryRepository.ArchiveResult.REPLACEMENT_REQUIRED, tryArchive())
        assertEquals(CategoryRepository.ArchiveResult.ARCHIVED, tryArchive("replacement"))
        assertEquals("replacement", db.transactionDao().getRowForCloudMerge("tx")!!.categoryLocalId)
    }
}
