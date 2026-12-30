package cn.tingmo.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.initializer

class MainActivity : ComponentActivity() {
    private var accepted by mutableStateOf(false)
    private val model by
        viewModels<Reader> {
            androidx.lifecycle.viewmodel.viewModelFactory {
                initializer { Reader(application) }
            }
        }
    var readerKey: ((android.view.KeyEvent) -> Boolean)? = null

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent) =
        readerKey?.invoke(event) == true || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent) =
        readerKey?.invoke(event) == true || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        accepted = UserAgreement.accepted(this)
        if (accepted) open(intent, savedInstanceState == null)
        setContent {
            if (accepted) PrivateScreen(this, model)
            else WelcomeAgreement(
                accept = {
                    UserAgreement.accept(this)
                    accepted = true
                    open(intent)
                },
                exit = ::finish,
            )
        }
    }

    override fun onStop() {
        if (accepted && !isChangingConfigurations) model.access.leave()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (accepted) model.access.enter()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (accepted) open(intent) else setIntent(intent)
    }

    private fun open(intent: Intent, receive: Boolean = true) {
        if (intent.action == "player") model.go(Screen.Play)
        if (receive) model.receive(intent)
    }
}
