# Nothing is minified (see payload/build.gradle), so this file exists only so a
# fork that turns R8 on has a place to add keeps. The payload uses no reflection
# on its own classes; the only reflective surface is org.json, which is part of
# the platform.
-keep class com.zaka.nexus.** { *; }
