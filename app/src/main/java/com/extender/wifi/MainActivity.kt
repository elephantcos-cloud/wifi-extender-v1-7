package com.extender.wifi

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels

class MainActivity : ComponentActivity() {

    private val vm: ExtenderViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ExtenderTheme {
                MainScreen(vm)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshEnv()
    }
}
