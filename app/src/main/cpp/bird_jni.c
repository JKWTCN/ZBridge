/* SPDX-License-Identifier: MIT */
#include <jni.h>
#include "bird_inference.h"

/* Calls are serialized by LegacyBirdDetector.detect on the phone. */
JNIEXPORT jintArray JNICALL
Java_com_icloudwar_zbridge_LegacyBirdDetector_detectNative(JNIEnv *env,jobject self,jbyteArray pixels,
                                                   jint left,jint top,jint right,jint bottom)
{
    (void)self;
    enum { WIDTH=384, HEIGHT=256, ROWS=BIRD_INPUT*HEIGHT/WIDTH };
    if ((*env)->GetArrayLength(env,pixels)!=WIDTH*HEIGHT || left<0 || top<0 ||
        left>=right || top>=bottom || right>WIDTH || bottom>HEIGHT) return 0;
    jbyte *image=(*env)->GetByteArrayElements(env,pixels,0);
    if (!image) return 0;
    static _Alignas(64) int16_t arena[BIRD_ARENA];
    const unsigned roi[]={left,top,right,bottom};
    struct bird_hit hit;
    bird_prepare_input(arena,(const unsigned char *)image,WIDTH,HEIGHT,WIDTH,ROWS);
    int found=bird_detect(arena,&hit,0,ROWS,roi);
    (*env)->ReleaseByteArrayElements(env,pixels,image,JNI_ABORT);
    if (!found) return 0;
    jintArray result=(*env)->NewIntArray(env,4);
    if (result) {
        const jint values[]={hit.x,hit.y,hit.width,hit.height};
        (*env)->SetIntArrayRegion(env,result,0,4,values);
    }
    return result;
}
