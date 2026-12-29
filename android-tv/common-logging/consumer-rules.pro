# Consumer ProGuard rules for the common-logging module.
# Gson reflection needs its data classes kept.
-keep class com.sendspin.logging.LokiSink$LogEntry { *; }
-keep class com.sendspin.logging.LokiSink$LokiPush { *; }
-keep class com.sendspin.logging.LokiSink$LokiStream { *; }
