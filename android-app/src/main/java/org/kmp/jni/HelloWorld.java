package org.kmp.jni;

/**
 * Same class name and native signature as the desktop example, so the
 * shared HelloWorld.cpp (Java_org_kmp_jni_HelloWorld_print) works
 * unchanged on Android.
 */
public class HelloWorld {
    public native void print();

    static {
        System.loadLibrary("HelloWorld");
    }
}
