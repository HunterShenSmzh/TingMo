package cn.tingmo.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer

class MainActivity : ComponentActivity() {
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
        if (intent.action == "player") model.go(Screen.Play)
        if (savedInstanceState == null) model.receive(intent)
        setContent { PrivateScreen(this, model) }
    }

    override fun onStop() {
        if (!isChangingConfigurations) model.access.leave()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        model.access.enter()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == "player") model.go(Screen.Play)
        model.receive(intent)
    }
}
