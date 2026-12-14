# The editor bridge is called from JavaScript by name.
-keepclassmembers class com.sloplvi.vault.EditorActivity$Bridge { @android.webkit.JavascriptInterface <methods>; }
