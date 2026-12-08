/* SPDX-License-Identifier: MIT */
#ifndef Z72_BIRD_INFERENCE_H
#define Z72_BIRD_INFERENCE_H

#include <stdint.h>

enum { BIRD_VALUE_LIMIT=4095 };
typedef uint32_t bird_word __attribute__((__may_alias__));
typedef int16_t bird_short __attribute__((__may_alias__));

struct bird_scale {
    int32_t bias,shift;
} __attribute__((__may_alias__));

static int bird_shift(int value,int shift)
{
    if (shift>0) return (value+(1<<(shift-1)))>>shift;
    return value*(1<<-shift);
}

static int16_t bird_clip(int value,int relu)
{
    const int lower=relu ? 0 : -BIRD_VALUE_LIMIT;
    if (value<lower) return lower;
    if (value>BIRD_VALUE_LIMIT) return BIRD_VALUE_LIMIT;
    return value;
}

static int bird_dot(const int16_t *left,const bird_short *right,unsigned pairs,int sum)
{
#if defined(__arm__)
    const bird_word *a=(const bird_word *)left,*b=(const bird_word *)right;
    while (pairs>=4) {
        __asm__("smlad %0, %1, %2, %0" : "+r"(sum) : "r"(a[0]),"r"(b[0]) : "cc");
        __asm__("smlad %0, %1, %2, %0" : "+r"(sum) : "r"(a[1]),"r"(b[1]) : "cc");
        __asm__("smlad %0, %1, %2, %0" : "+r"(sum) : "r"(a[2]),"r"(b[2]) : "cc");
        __asm__("smlad %0, %1, %2, %0" : "+r"(sum) : "r"(a[3]),"r"(b[3]) : "cc");
        a+=4;
        b+=4;
        pairs-=4;
    }
    while (pairs--) {
        __asm__("smlad %0, %1, %2, %0" : "+r"(sum) : "r"(*a++),"r"(*b++) : "cc");
    }
#else
    for (unsigned i=0;i<2*pairs;++i) sum+=left[i]*right[i];
#endif
    return sum;
}

static void bird_pointwise_serial(int16_t *dst,const int16_t *src,const unsigned char *params,
                                  unsigned count,unsigned in_ch,unsigned out_ch,int relu)
{
    const struct bird_scale *scale=(const struct bird_scale *)params;
    const bird_short *weights=(const bird_short *)(scale+out_ch);
    for (unsigned pixel=0;pixel<count;++pixel,src+=in_ch) {
        const bird_short *weight=weights;
        unsigned c=0;
        for (;c+4<=out_ch;c+=4,weight+=4*in_ch) {
            int sum0=scale[c].bias,sum1=scale[c+1].bias,sum2=scale[c+2].bias,sum3=scale[c+3].bias;
#if defined(__arm__)
            const bird_word *input=(const bird_word *)src,*taps=(const bird_word *)weight;
            unsigned groups=in_ch/4,value;
            /* Each four-word load supplies the same input pair to four
             * output channels. Generated inputs contain pairs of pairs. */
            __asm__ volatile(
                "1:\n\t"
                "ldr %[value], [%[input]], #4\n\t"
                "ldmia.w %[taps]!, {r4, r5, r6, r8}\n\t"
                "smlad %[s0], %[value], r4, %[s0]\n\t"
                "smlad %[s1], %[value], r5, %[s1]\n\t"
                "smlad %[s2], %[value], r6, %[s2]\n\t"
                "smlad %[s3], %[value], r8, %[s3]\n\t"
                "ldr %[value], [%[input]], #4\n\t"
                "ldmia.w %[taps]!, {r4, r5, r6, r8}\n\t"
                "smlad %[s0], %[value], r4, %[s0]\n\t"
                "smlad %[s1], %[value], r5, %[s1]\n\t"
                "smlad %[s2], %[value], r6, %[s2]\n\t"
                "smlad %[s3], %[value], r8, %[s3]\n\t"
                "subs %[groups], #1\n\t"
                "bne 1b"
                : [s0] "+&r"(sum0), [s1] "+&r"(sum1), [s2] "+&r"(sum2), [s3] "+&r"(sum3),
                  [input] "+&r"(input), [taps] "+&r"(taps), [groups] "+&r"(groups), [value] "=&r"(value)
                :
                : "r4","r5","r6","r8","cc","memory");
#else
            const bird_short *taps=weight;
            for (unsigned i=0;i<in_ch;i+=2,taps+=8) {
                sum0+=src[i]*taps[0]+src[i+1]*taps[1];
                sum1+=src[i]*taps[2]+src[i+1]*taps[3];
                sum2+=src[i]*taps[4]+src[i+1]*taps[5];
                sum3+=src[i]*taps[6]+src[i+1]*taps[7];
            }
#endif
            *dst++=bird_clip(bird_shift(sum0,scale[c].shift),relu);
            *dst++=bird_clip(bird_shift(sum1,scale[c+1].shift),relu);
            *dst++=bird_clip(bird_shift(sum2,scale[c+2].shift),relu);
            *dst++=bird_clip(bird_shift(sum3,scale[c+3].shift),relu);
        }
        for (;c<out_ch;++c,weight+=in_ch) {
            int sum=bird_dot(src,weight,in_ch/2,scale[c].bias);
            *dst++=bird_clip(bird_shift(sum,scale[c].shift),relu);
        }
    }
}

/* All spatial layers use zero padding and odd kernels. */
static const int16_t bird_zeros[192];

static void bird_window(const int16_t **samples,const int16_t *src,
                        const int16_t *padding,int x,int y,int width,int height,
                        int channels,int kernel)
{
    const int start_x=x-kernel/2,start_y=y-kernel/2;
    const int stride=width*channels;
#ifndef Z72_BIRD_CROP_PADDING
    (void)padding;
#endif
    for (int dy=0;dy<kernel;++dy) {
        const int py=start_y+dy;
        const int16_t *row=0;
        if ((unsigned)py<(unsigned)height) row=src+py*stride;
#ifdef Z72_BIRD_CROP_PADDING
        else if (padding) {
            const int border_row=py<0 ? py+kernel/2 : py-height+kernel/2;
            row=padding+border_row*stride;
        }
#endif
        for (int dx=0;dx<kernel;++dx) {
            const int px=start_x+dx;
            *samples++=row && (unsigned)px<(unsigned)width ? row+px*channels : bird_zeros;
        }
    }
}

static void bird_first_conv(int16_t *dst,const int16_t *src,const unsigned char *params,
                            int width,int height,int in_ch,unsigned out_ch,int kernel,int stride,int relu)
{
    const struct bird_scale *scale=(const struct bird_scale *)params;
    const bird_short *weights=(const bird_short *)(scale+out_ch);
    for (int y=0;y<height;y+=stride) {
        for (int x=0;x<width;x+=stride) {
            const int16_t *samples[9];
            _Alignas(4) int16_t patch[10];
            bird_window(samples,src,0,x,y,width,height,in_ch,kernel);
            for (unsigned i=0;i<9;++i) patch[i]=*samples[i];
            patch[9]=0;
            for (unsigned c=0;c<out_ch;++c) {
                int sum=bird_dot(patch,weights+c*10,5,scale[c].bias);
                *dst++=bird_clip(bird_shift(sum,scale[c].shift),relu);
            }
        }
    }
}

static __attribute__((always_inline)) inline
void bird_depthwise_kernel(int16_t *dst,const int16_t *src,const unsigned char *params,
                           int width,int height,int channels,unsigned out_ch,int kernel,int stride,int relu,
                           const int16_t *padding)
{
    const struct bird_scale *scale=(const struct bird_scale *)params;
    const bird_short *weights=(const bird_short *)(scale+out_ch);
    const unsigned count=kernel*kernel;
    for (int y=0;y<height;y+=stride) {
        for (int x=0;x<width;x+=stride) {
            const int16_t *samples[25];
            bird_window(samples,src,padding,x,y,width,height,channels,kernel);
            const bird_short *weight=weights;
            for (unsigned c=0;c<out_ch;++c,weight+=count+1) {
                int sum=scale[c].bias;
                #pragma clang loop unroll(full)
                for (unsigned i=0;i<count;++i) sum+=samples[i][c]*weight[i];
                *dst++=bird_clip(bird_shift(sum,scale[c].shift),relu);
            }
        }
    }
}

static void bird_depthwise(int16_t *dst,const int16_t *src,const unsigned char *params,
                           int width,int height,int channels,unsigned out_ch,int kernel,int stride,int relu,
                           const int16_t *padding)
{
    if (kernel==3) bird_depthwise_kernel(dst,src,params,width,height,channels,out_ch,3,stride,relu,padding);
    else bird_depthwise_kernel(dst,src,params,width,height,channels,out_ch,5,stride,relu,padding);
}

static void bird_pool(int16_t *dst,const int16_t *src,int width,int height,int channels,int shift,int maximum,
                      const int16_t *padding)
{
    for (int y=0;y<height;y+=2) {
        for (int x=0;x<width;x+=2) {
            const int16_t *samples[9];
            bird_window(samples,src,padding,x,y,width,height,channels,3);
            for (int c=0;c<channels;++c) {
                int value=0;
                for (unsigned i=0;i<9;++i) {
                    const int sample=samples[i][c];
                    if (maximum) {
                        if (sample>value) value=sample;
                    } else {
                        value+=sample;
                    }
                }
                if (!maximum) value=(value+4)/9;
                *dst++=bird_clip(bird_shift(value,shift),0);
            }
        }
    }
}

static void bird_resize(int16_t *dst,const int16_t *src,unsigned width,unsigned height,unsigned channels,int shift)
{
    for (unsigned y=0;y<height*2;++y)
        for (unsigned x=0;x<width*2;++x) {
            const int16_t *sample=src+((y/2)*width+x/2)*channels;
            for (unsigned c=0;c<channels;++c) *dst++=bird_clip(bird_shift(sample[c],shift),0);
        }
}

static void bird_add(int16_t *dst,const int16_t *left,const int16_t *right,
                     unsigned count,int left_shift,int right_shift,int relu)
{
    for (unsigned i=0;i<count;++i) {
        int value=bird_shift(left[i],left_shift)+bird_shift(right[i],right_shift);
        dst[i]=bird_clip(value,relu);
    }
}

static void bird_concat(int16_t *dst,const int16_t *src,unsigned count,
                        unsigned in_ch,unsigned out_ch,int shift)
{
    for (unsigned p=0;p<count;++p,dst+=out_ch,src+=in_ch)
        for (unsigned c=0;c<in_ch;++c) dst[c]=bird_clip(bird_shift(src[c],shift),0);
}

static void bird_shuffle(int16_t *even,int16_t *odd,const int16_t *left,const int16_t *right,
                        unsigned count,unsigned channels,int le,int lo,int re,int ro)
{
    const unsigned half=channels/2;
    for (unsigned p=0;p<count;++p,even+=channels,odd+=channels,left+=channels,right+=channels)
        for (unsigned c=0;c<half;++c) {
            even[c]=bird_clip(bird_shift(left[c*2],le),0);
            odd[c]=bird_clip(bird_shift(left[c*2+1],lo),0);
            even[c+half]=bird_clip(bird_shift(right[c*2],re),0);
            odd[c+half]=bird_clip(bird_shift(right[c*2+1],ro),0);
        }
}

#ifdef Z72_BIRD_PARALLEL_POINTWISE
static void bird_pointwise(int16_t *dst,const int16_t *src,const unsigned char *params,
                           unsigned count,unsigned in_ch,unsigned out_ch,int relu);
#else
#define bird_pointwise bird_pointwise_serial
#endif
#include "bird_model.inc"

static unsigned bird_div(unsigned numerator,unsigned denominator)
{
    /* Android armeabi-v7a also covers CPUs without hardware integer divide. */
    return numerator/denominator;
}

struct bird_axis {
    uint16_t low,high,weight;
};

static struct bird_axis bird_axis_at(unsigned pixel,unsigned extent,unsigned output)
{
    /* Pixel-center mapping in Q8, with replication at the two edges. */
    int position=(int)bird_div((2*pixel+1)*extent*128,output)-128;
    int edge=(int)(extent-1)*256;
    if (position<0) position=0;
    if (position>=edge) return (struct bird_axis){extent-1,extent-1,0};
    unsigned low=(unsigned)position>>8;
    return (struct bird_axis){low,low+1,(unsigned)position&255};
}

static void bird_prepare_input(int16_t *dst,const unsigned char *src,
                               unsigned width,unsigned height,unsigned stride,unsigned rows)
{
    struct bird_axis columns[BIRD_INPUT];
    const unsigned top_rows=(BIRD_INPUT_HEIGHT-rows)/2;
    for (unsigned i=0;i<top_rows*BIRD_INPUT;++i) *dst++=0;
    for (unsigned x=0;x<BIRD_INPUT;++x) columns[x]=bird_axis_at(x,width,BIRD_INPUT);
    for (unsigned y=0;y<rows;++y) {
        struct bird_axis row=bird_axis_at(y,height,rows);
        const unsigned char *top=src+row.low*stride,*bottom=src+row.high*stride;
        for (unsigned x=0;x<BIRD_INPUT;++x) {
            struct bird_axis col=columns[x];
            unsigned upper=top[col.low]*(256-col.weight)+top[col.high]*col.weight;
            unsigned lower=bottom[col.low]*(256-col.weight)+bottom[col.high]*col.weight;
            unsigned pixel=(upper*(256-row.weight)+lower*row.weight+32768)>>16;
            *dst++=16*pixel+(15*pixel+127)/255;
        }
    }
    for (unsigned i=0;i<(BIRD_INPUT_HEIGHT-rows-top_rows)*BIRD_INPUT;++i) *dst++=0;
}

struct bird_hit {
    /* Center and size in Q16 fractions of the source image. */
    uint16_t x,y,width,height;
};

struct bird_score {
    uint64_t peak;
    unsigned cells;
};

static unsigned bird_exp_neg(unsigned x)
{
    /* Q15 exp(-2^n/64), for the logits' fixed Q6 representation. */
    static const uint16_t factors[]={32260,31760,30783,28918,25520,19875,12055,4435,600,11};
    unsigned result=32768;
    if (x>=1024) return 0;
    for (unsigned bit=0;x;++bit,x>>=1)
        if (x&1) result=(result*factors[bit]+16384)>>15;
    return result;
}

static unsigned bird_sigmoid(int x)
{
    unsigned factor=bird_exp_neg(x<0 ? -x : x);
    unsigned value=bird_div(32768u*1024,32768u+factor);
    return x<0 ? 1024-value : value;
}

static unsigned bird_normalize_center(int grid,int logit)
{
    /* tanh(x) == 2 * sigmoid(2x) - 1. */
    int value=grid*1024+(int)bird_sigmoid(logit*2)*2-1024;
    if (value<0) value=0;
    if (value>=BIRD_GRID*1024) return 65535;
    return (unsigned)value*64/BIRD_GRID;
}

static int bird_detect(int16_t *arena,struct bird_hit *hit,struct bird_score *diagnostic,unsigned rows,
                       const unsigned *roi)
{
    bird_forward(arena);
    const int16_t *obj=arena+BIRD_OBJECT_OFFSET,*box=arena+BIRD_BOX_OFFSET;
    const int16_t *classes=arena+BIRD_CLASS_OFFSET;
    const unsigned top_rows=(BIRD_INPUT-rows)/2;
    const unsigned grid_top=(BIRD_GRID-BIRD_GRID_ROWS)/2;
    /* The upstream score is objectness^0.6 * class^0.4. Compare its fifth
     * power, using Q10 probabilities, to avoid fractional powers on target. */
    uint64_t best=UINT64_C(307)*307*307*307*307;
    int found=0;
    for (unsigned i=0;i<BIRD_GRID*BIRD_GRID_ROWS;++i,box+=4,classes+=BIRD_CLASSES) {
        unsigned objectness=bird_sigmoid(obj[i]);
        if (objectness<128) continue;
        int max=classes[BIRD_CLASS];
        unsigned sum=0;
        for (unsigned c=0;c<BIRD_CLASSES;++c) {
            if (classes[c]>max) {
                sum=0;
                break;
            }
            sum+=bird_exp_neg(max-classes[c]);
        }
        if (!sum) continue;
        unsigned cls=bird_div(32768u*1024,sum);
        uint64_t score=(uint64_t)objectness*objectness*objectness*cls*cls;
        if (diagnostic) {
            ++diagnostic->cells;
            if (score>diagnostic->peak) diagnostic->peak=score;
        }
        if (score<=best) continue;
        unsigned width=bird_sigmoid(box[2]),height=bird_sigmoid(box[3]);
        if (width<32 || height<32 || width>=1016 || height>=1016) continue;
        /* Decode in the original square grid to retain the box scale. */
        unsigned y=bird_normalize_center(i/BIRD_GRID+grid_top,box[1])*BIRD_INPUT-top_rows*65536u;
        if (y>=rows*65536u) continue;
        unsigned cx=bird_normalize_center(i%BIRD_GRID,box[0]),cy=bird_div(y,rows);
        if (roi && (cx*384u>>16)<roi[0]) continue;
        if (roi && (cy*256u>>16)<roi[1]) continue;
        if (roi && ((cx*384u>>16)>=roi[2] || (cy*256u>>16)>=roi[3])) continue;
        height=bird_div((height<<6)*BIRD_INPUT,rows);
        best=score;
        hit->x=cx;
        hit->y=cy;
        hit->width=width<<6;
        hit->height=height>65535 ? 65535 : height;
        found=1;
    }
    return found;
}

#endif
