package com.ayush.twshealth

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.widget.Switch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LifecycleAndServiceTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        Db.resetForTest()
        Prefs.get(app).edit().clear().commit()
        Db.get(app).clear()
        shadowOf(app).clearStartedServices()
    }

    @After
    fun tearDown() {
        Db.resetForTest()
    }

    @Test
    fun bootReceiverRespectsMonitoringPreferenceAndPermissions() {
        val receiver = BootReceiver()
        val bootIntent = Intent(Intent.ACTION_BOOT_COMPLETED)

        // 1. Monitoring OFF + permission granted -> must NOT start service
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        Prefs.setMonitoringEnabled(app, false)
        receiver.onReceive(app, bootIntent)
        assertNull(shadowOf(app).nextStartedService)

        // 2. Monitoring ON + permission denied -> must NOT start service
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        Prefs.setMonitoringEnabled(app, true)
        receiver.onReceive(app, bootIntent)
        assertNull(shadowOf(app).nextStartedService)

        // 3. Monitoring ON + permission granted -> starts TrackerService
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        receiver.onReceive(app, bootIntent)
        val started = shadowOf(app).nextStartedService
        assertNotNull(started)
        assertEquals(TrackerService::class.java.name, started?.component?.className)
    }

    @Test
    fun serviceStopsImmediatelyWhenMonitoringDisabled() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        Prefs.setMonitoringEnabled(app, false)

        val controller = Robolectric.buildService(TrackerService::class.java)
        val service = controller.create().startCommand(0, 0).get()
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(service.pollScheduled)
    }

    @Test
    fun disconnectedStateSchedulesNoPollingAndStopActionPersistsOff() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        Prefs.setMonitoringEnabled(app, true)
        Prefs.setTarget(app, "11:22:33:44:55:66", "Noise Buds Trance")

        val controller = Robolectric.buildService(TrackerService::class.java)
        val service = controller.create().startCommand(0, 0).get()

        // Disconnected: no polling timer scheduled, notification includes Stop action
        assertFalse(service.pollScheduled)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = shadowOf(nm).getNotification(1)
        assertNotNull(notif)
        assertTrue(notif.actions.any { it.title == "Stop" })

        // Trigger notification Stop action -> disables pref, clears notification, stops self
        service.onStartCommand(Intent(app, TrackerService::class.java).setAction(TrackerService.ACTION_STOP), 0, 1)
        assertFalse(Prefs.isMonitoringEnabled(app))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertEquals("MONITORING_OFF", Db.get(app).events(5).firstOrNull()?.kind)
    }

    @Test
    fun connectedUnavailableBatteryDoesNotStoreZeroAndDisconnectStopsPolling() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val mac = "AA:BB:CC:DD:EE:FF"
        Prefs.setMonitoringEnabled(app, true)
        Prefs.setTarget(app, mac, "Noise Buds Trance")

        val btMgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val btDev: BluetoothDevice = btMgr.adapter.getRemoteDevice(mac)

        val controller = Robolectric.buildService(TrackerService::class.java)
        val service = controller.create().startCommand(0, 0).get()

        // Simulate ACL_CONNECTED broadcast
        app.sendBroadcast(
            Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, btDev)
        )
        shadowOf(app.mainLooper).idle()

        // Session should be open, unavailable reading must NOT fabricate 0%
        val openSess = Db.get(app).open()
        assertNotNull(openSess)
        assertTrue(openSess!!.pts.isEmpty())
        assertEquals(Prefs.STATUS_UNAVAILABLE, Prefs.batteryStatus(app))
        assertTrue(service.pollScheduled)

        // Simulate BATTERY_LEVEL_CHANGED broadcast -> stores real reading
        app.sendBroadcast(
            Intent(TrackerService.BATTERY_ACTION)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, btDev)
                .putExtra(TrackerService.BATTERY_EXTRA, 82)
        )
        shadowOf(app.mainLooper).idle()

        val afterRead = Db.get(app).open()!!
        assertEquals(1, afterRead.pts.size)
        assertEquals(82, afterRead.pts[0].second)
        assertEquals(Prefs.STATUS_OK, Prefs.batteryStatus(app))
        assertEquals("broadcast", Prefs.batterySource(app))

        // Simulate Bluetooth turning OFF -> ends session and stops polling
        app.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)
        )
        shadowOf(app.mainLooper).idle()

        assertNull(Db.get(app).open())
        assertFalse(service.pollScheduled)
        val closed = Db.get(app).sessions().last()
        assertTrue(closed.t1 > 0L)
    }

    @Test
    fun aclDisconnectEndsSessionAndStopsPollingWhenProfilesDisconnected() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val mac = "AA:BB:CC:DD:EE:11"
        Prefs.setMonitoringEnabled(app, true)
        Prefs.setTarget(app, mac, "Noise Buds Trance")

        val btMgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val btDev: BluetoothDevice = btMgr.adapter.getRemoteDevice(mac)

        val controller = Robolectric.buildService(TrackerService::class.java)
        val service = controller.create().startCommand(0, 0).get()

        app.sendBroadcast(
            Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, btDev)
        )
        shadowOf(app.mainLooper).idle()
        assertNotNull(Db.get(app).open())
        assertTrue(service.pollScheduled)

        app.sendBroadcast(
            Intent(BluetoothDevice.ACTION_ACL_DISCONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, btDev)
        )
        shadowOf(app.mainLooper).idle()

        assertNull(Db.get(app).open())
        assertFalse(service.pollScheduled)
        assertEquals("DISCONNECTED", Db.get(app).events(5).firstOrNull()?.kind)
    }

    @Test
    fun mainActivityMonitoringSwitchControlsServiceAndClosesActiveSessionOnOff() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
        val activity = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().get()

        // Default on fresh install: monitoring OFF, no service started
        assertFalse(Prefs.isMonitoringEnabled(app))
        assertNull(shadowOf(app).nextStartedService)

        // Toggle switch ON -> enables monitoring and starts TrackerService
        val toggle = findSwitch(activity.window.decorView)
        assertNotNull(toggle)
        assertFalse(toggle!!.isChecked)
        toggle.isChecked = true
        shadowOf(app.mainLooper).idle()

        assertTrue(Prefs.isMonitoringEnabled(app))
        assertEquals(TrackerService::class.java.name, shadowOf(app).nextStartedService?.component?.className)

        // Simulate an active open session, then toggle switch OFF -> closes session and stops service
        val sid = Db.get(app).startSession("Noise Buds Trance", System.currentTimeMillis() - 60_000L)
        toggle.isChecked = false
        shadowOf(app.mainLooper).idle()

        assertFalse(Prefs.isMonitoringEnabled(app))
        assertNull(Db.get(app).open())
        val closed = Db.get(app).sessions().first { it.id == sid }
        assertTrue(closed.t1 > 0L)
        assertEquals(TrackerService::class.java.name, shadowOf(app).nextStoppedService?.component?.className)
    }

    private fun findSwitch(root: android.view.View): Switch? {
        if (root is Switch) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findSwitch(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
}
