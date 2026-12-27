#include <jni.h>
jsize bytes_len(JNIEnv *env, jbyteArray input) {
    return (*env)->GetArrayLength(env,input);
}
int read_bytes(JNIEnv *env, jbyteArray input, jbyte *buf, jsize n) {
    (*env)->GetByteArrayRegion(env,input,0,n,buf);
    return (*env)->ExceptionCheck(env);
}
jbyteArray make_bytes(JNIEnv *env, const jbyte *buf, jsize n) {
    jbyteArray ret=(*env)->NewByteArray(env,n);
    if (ret) (*env)->SetByteArrayRegion(env,ret,0,n,buf);
    return ret;
}
