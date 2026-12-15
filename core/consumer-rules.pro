# SMBJ dispatches session and connection lifecycle events with MBassador.
-keepattributes RuntimeVisibleAnnotations
-keepclassmembers class com.hierynomus.smbj.** {
    @net.engio.mbassy.listener.Handler <methods>;
}
# SubscriptionFactory creates the default invocation by constructor lookup.
-keep,allowobfuscation class net.engio.mbassy.dispatch.ReflectiveHandlerInvocation {
    public <init>(net.engio.mbassy.subscription.SubscriptionContext);
}
# Kerberos is optional on Java SE. Android uses the NTLM authenticator.
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.kerberos.**
# MBassador expression filters are optional. SMBJ only subscribes with plain @Handler.
-dontwarn javax.el.BeanELResolver
-dontwarn javax.el.ELContext
-dontwarn javax.el.ELResolver
-dontwarn javax.el.ExpressionFactory
-dontwarn javax.el.FunctionMapper
-dontwarn javax.el.ValueExpression
-dontwarn javax.el.VariableMapper

# glcn: nfs-client (NAS shares over NFS) and its Netty 3: optional integrations are absent on Android.
-dontwarn org.slf4j.impl.**
-dontwarn org.jboss.netty.**
-dontwarn org.apache.commons.lang3.**
-dontwarn com.sun.security.auth.module.**
-keep class com.hierynomus.security.bc.** { *; }
-keep class com.emc.ecs.nfsclient.** { *; }
-keep class org.jboss.netty.channel.socket.nio.** { *; }
