# The native library looks up Automerge classes, constructors and fields by name.
-keep class org.automerge.** { *; }
# Glance invokes callbacks by class name from RemoteViews.
-keep class * implements androidx.glance.appwidget.action.ActionCallback { public <init>(); }
