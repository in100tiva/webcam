package com.phonewebcam.mobile;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        // Plugins próprios precisam estar registrados antes do bridge subir.
        registerPlugin(PhoneWebcamPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
