package com.monroeworld.dirduo

import android.app.Application
import com.monroeworld.dirduo.jobs.JobCenter
import com.monroeworld.dirduo.net.ServerStore
import com.monroeworld.dirduo.pair.PeerManager

class App : Application() {
    lateinit var peers: PeerManager
        private set
    lateinit var jobs: JobCenter
        private set

    lateinit var servers: ServerStore
        private set

    override fun onCreate() {
        super.onCreate()
        peers = PeerManager(this)
        servers = ServerStore(this)
        jobs = JobCenter(this)
    }
}
