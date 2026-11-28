const fs=require('fs');let p='app/src/androidTest/java/com/astrovno/driveguard/IntegrationTest.kt',s=fs.readFileSync(p,'utf8');const pos=s.lastIndexOf('\n}');s=s.slice(0,pos)+`
    @Test fun systemGpsUpdatesSpeedAndExpiresStaleFixes() {
        val manager = ui.activity.getSystemService(android.location.LocationManager::class.java)
        val provider = android.location.LocationManager.GPS_PROVIDER
        shell("appops set com.astrovno.driveguard android:mock_location allow")
        try {
            @Suppress("DEPRECATION")
            manager.addTestProvider(provider,false,true,false,false,true,true,true,android.location.Criteria.POWER_LOW,android.location.Criteria.ACCURACY_FINE)
            manager.setTestProviderEnabled(provider,true)
            ui.activityRule.scenario.onActivity { ContextCompat.startForegroundService(it,Intent(it,TripTrackingService::class.java)) }
            ui.waitUntil(20000) { vm.trip.value.active }
            fun fix(longitude: Double) {
                manager.setTestProviderLocation(provider,android.location.Location(provider).apply {
                    latitude = 52.5; this.longitude = longitude; accuracy = 3f; speed = 20f; bearing = 90f
                    speedAccuracyMetersPerSecond = 1f
                    elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos(); time = System.currentTimeMillis()
                })
            }
            fix(13.4)
            ui.waitUntil(10000) { vm.trip.value.speedMps == 20f }
            ui.onNodeWithText("72").assertExists()
            val tick = vm.trip.value.elapsedSeconds
            ui.waitUntil(5000) { vm.trip.value.elapsedSeconds >= tick + 2 }
            fix(13.4005)
            ui.waitUntil(10000) { vm.trip.value.distanceMeters > 0 }
            assertFalse(vm.trip.value.demo)
            assertNull(vm.trip.value.limitKmh)
            save("gps-live-provider.png")
            ui.waitUntil(15000) { vm.trip.value.quality.stale && vm.trip.value.speedMps == null }
            manager.setTestProviderEnabled(provider,false)
            ui.waitUntil(5000) { vm.trip.value.quality.status == GpsStatus.DISABLED }
            save("gps-disabled.png")
        } finally {
            runCatching { manager.removeTestProvider(provider) }
            shell("appops set com.astrovno.driveguard android:mock_location default")
        }
    }
`+s.slice(pos);fs.writeFileSync(p,s);
