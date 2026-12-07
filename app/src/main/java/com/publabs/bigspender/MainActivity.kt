package com.publabs.bigspender

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.publabs.bigspender.ui.BigSpenderRoot
import com.publabs.bigspender.ui.theme.BigSpenderTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            BigSpenderTheme {
                BigSpenderRoot()
            }
        }
    }
}
