package mby.selfpush

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dagger.hilt.android.AndroidEntryPoint
import mby.selfpush.navigation.SelfpushNavDisplay
import mby.selfpush.ui.theme.SelfpushTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            SelfpushTheme {
                SelfpushNavDisplay()
            }
        }
    }
}
