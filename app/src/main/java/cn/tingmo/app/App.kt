package cn.tingmo.app

import android.app.Application
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

class TingMo : Application() {
    val db by lazy { Library(this) }
    val vault by lazy { Vault(this) }
    val api by lazy { Cloud() }
    internal val immersiveAudio by lazy { Immersion(this) }
    internal val productionLog by lazy { ProductionLog(this) }
    internal val backgroundProduction by lazy { BackgroundProduction(this) }
    val listening = MutableStateFlow<Listening?>(null)
    internal val plans by lazy { ListeningPlans(this, db) }
    internal val buffering = MutableStateFlow("")
    var deck: ListenService? = null
    val notice = MutableStateFlow("")
    val active = MutableStateFlow<Progress?>(null)
    internal val retakes = java.util.concurrent.atomic.AtomicReference<RetakePlan?>()
    val startup = CompletableDeferred<Unit>()

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                LocalArchive.recover(this@TingMo, db)
                db.recover()
                cleanSharedChapters(this@TingMo)
                startup.complete(Unit)
            } catch (e: Exception) {
                startup.completeExceptionally(e)
                return@launch
            }
            db.autoMp3.run()
        }
    }
}
