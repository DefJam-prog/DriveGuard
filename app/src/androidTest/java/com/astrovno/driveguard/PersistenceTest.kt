package com.astrovno.driveguard
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.astrovno.driveguard.data.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
@RunWith(AndroidJUnit4::class)
class PersistenceTest {
    private lateinit var db: DriveGuardDatabase
    @Before fun setup() { db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(),DriveGuardDatabase::class.java).build() }
    @After fun close() { db.close() }
    @Test fun deleteTripCascadesTrackAndEvents() = runBlocking {
        val dao = db.trips()
        val id = dao.insert(TripEntity(start = 10,end = 20,seconds = 10,meters = 40.0,maxMps = 5f,finished = true))
        dao.insert(TrackPoint(tripId=id,latitude=52.0,longitude=13.0,time=10))
        dao.insert(EventEntity(tripId=id,title="test",time=10,source="test",details="test"))
        assertEquals(1,dao.track(id).first().size)
        dao.delete(id)
        assertTrue(dao.observeTrips().first().isEmpty()); assertTrue(dao.track(id).first().isEmpty()); assertTrue(dao.observeEvents().first().isEmpty())
    }
    @Test fun processRecoveryDoesNotResumeGpsOrLoseCheckpoint() = runBlocking {
        val dao = db.trips(); dao.insert(TripEntity(start=10,end=20,seconds=10,meters=40.0,maxMps=5f))
        assertTrue(dao.observeTrips().first().isEmpty()); dao.recoverInterrupted()
        val recovered = dao.observeTrips().first().single(); assertTrue(recovered.interrupted); assertTrue(recovered.finished); assertEquals(40.0,recovered.meters,0.0)
    }
    @Test fun retentionPreservesActiveTrip() = runBlocking {
        val dao=db.trips(); dao.insert(TripEntity(start=1,end=2,seconds=1,meters=1.0,maxMps=1f,finished=true))
        dao.insert(TripEntity(start=1,end=2,seconds=1,meters=1.0,maxMps=1f,finished=false))
        dao.expire(100); assertTrue(dao.observeTrips().first().isEmpty()); dao.recoverInterrupted(); assertEquals(1,dao.observeTrips().first().size)
    }
    @Test fun preferencesSurviveNewRepositoryInstance() = runBlocking {
        val context: android.content.Context = ApplicationProvider.getApplicationContext()
        val repository=SettingsRepository(context)
        val before=repository.settings.first().sound
        repository.set("sound",!before)
        assertEquals(!before,SettingsRepository(context).settings.first().sound)
        repository.set("sound",before)
    }
}
