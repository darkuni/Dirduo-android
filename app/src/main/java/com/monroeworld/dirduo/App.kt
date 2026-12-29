package com.monroeworld.dirduo

import android.app.Application
import com.monroeworld.dirduo.jobs.JobCenter
import com.monroeworld.dirduo.net.ServerStore
import com.monroeworld.dirduo.pair.PeerManager
import com.monroeworld.dirduo.update.UpdateManager
import com.monroeworld.dirduo.vault.VaultManager
import com.monroeworld.dirduo.web.WebAccess

class App : Application() {
    lateinit var peers: PeerManager
        private set
    lateinit var jobs: JobCenter
        private set

    lateinit var servers: ServerStore
        private set

    lateinit var vault: VaultManager
        private set
    lateinit var web: WebAccess
        private set

    lateinit var updates: UpdateManager
        private set

    override fun onCreate() {
        super.onCreate()
        peers = PeerManager(this)
        servers = ServerStore(this)
        vault = VaultManager(this)
        web = WebAccess(this)
        jobs = JobCenter(this)
        updates = UpdateManager(this)
    }
}
