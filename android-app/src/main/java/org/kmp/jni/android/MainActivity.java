package org.kmp.jni.android;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import org.kmp.jni.HelloWorld;

public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        System.loadLibrary("HelloWorld");
        new HelloWorld().print();

        TextView textView = new TextView(this);
        textView.setText("libHelloWorld.so loaded, native print() called.\n"
                + "See logcat/stdout for \"Hello from C++ World!\"");
        textView.setTextSize(18f);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        textView.setPadding(padding, padding, padding, padding);
        setContentView(textView);
    }
}
