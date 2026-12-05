package com.screamingyellowfish.media

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.screamingyellowfish.media.ui.theme.SYFMediaTheme

/**
 * Android entry activity. Shows the template greeting. Desktop playback is not
 * started here. The activity owns the Compose view for its lifetime.
 */
class MainActivity : ComponentActivity() {
    /**
     * Enables edge-to-edge and sets the themed greeting. [savedInstanceState] is unused.
     * Called on the main thread by the platform.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SYFMediaTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Greeting(
                        name = "Android",
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }
    }
}

/**
 * Renders `Hello` plus [name]. Called from [MainActivity] and [GreetingPreview].
 *
 * @param name Name inserted into the greeting. Not localized.
 * @param modifier Padding from the scaffold, or the default empty modifier.
 */
@Composable
fun Greeting(name: String, modifier: Modifier = Modifier) {
    Text(
        text = "Hello $name!",
        modifier = modifier
    )
}

/** Studio preview of [Greeting] with the name Android. Not used at runtime. */
@Preview(showBackground = true)
@Composable
fun GreetingPreview() {
    SYFMediaTheme {
        Greeting("Android")
    }
}