# Keep Parcelable models passed across Work Profile Intent boundaries
-keepclassmembers class com.appcloner.work.data.model.** { *; }
-keep class com.appcloner.work.admin.ClonerDeviceAdminReceiver { *; }
-keep class engine.** { *; }
-keep class go.** { *; }
