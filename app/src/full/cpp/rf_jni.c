#define RF_LIB
#include <time.h>
#include "hwdriver.c"
#include <jni.h>
#include <android/log.h>

#define A(...) __android_log_print(ANDROID_LOG_INFO, "ax56rf", __VA_ARGS__)
#define REC 56

static int g_tuned = -1;
static int g_tx_cal_ch = -1;
static struct timespec g_t0;
static int g_sig = 0, g_have_sig = 0;
static int parse_units(const uint8_t*rb, int tr, uint8_t*o, int cap);

static uint8_t* slurp(const char*path, long*outsz){
  FILE*f=fopen(path,"rb"); if(!f) return NULL;
  fseek(f,0,SEEK_END); long sz=ftell(f); fseek(f,0,SEEK_SET);
  uint8_t*b=malloc(sz); if(!b){ fclose(f); return NULL; }
  if(fread(b,1,sz,f)!=(size_t)sz){ free(b); fclose(f); return NULL; }
  fclose(f); *outsz=sz; return b;
}

static void tune(int ch){
  do_setch(ch); do_rck(0); do_rck(1);
  g_tuned=ch;
  clock_gettime(CLOCK_MONOTONIC,&g_t0);
}

JNIEXPORT jint JNICALL
Java_apk_microspec_Ax56_nativeAttach(JNIEnv*env, jclass cls, jint fd, jint channel,
    jstring jfw, jstring jblob, jlong startByte, jstring jlog){
  (void)cls;
  const char*fw   = (*env)->GetStringUTFChars(env, jfw,   NULL);
  const char*blobp= (*env)->GetStringUTFChars(env, jblob, NULL);
  const char*logp = jlog ? (*env)->GetStringUTFChars(env, jlog, NULL) : NULL;

  if(dev){ libusb_release_interface(dev,0); libusb_close(dev); dev=NULL; libusb_exit(NULL); }
  if(LOG && LOG!=stderr) fclose(LOG);
  LOG = logp ? fopen(logp,"w") : NULL; if(!LOG) LOG=stderr;
  g_txfd  = fd;
  g_fwpath = strdup(fw);
  g_tuned = -1; g_tx_cal_ch = -1; g_have_sig = 0;
  A("nativeAttach fd=%d ch=%d fw=%s blob=%s start=%ld", fd, channel, fw, blobp, (long)startByte);

  int ret = 0;
  libusb_set_option(NULL, LIBUSB_OPTION_NO_DEVICE_DISCOVERY);
  if(libusb_init(NULL) < 0){ P("libusb init fail\n"); ret=-1; goto done; }
  if(reopen() < 0){ P("wrap fd fail (fd=%d)\n", fd); ret=-2; goto done; }
  P("entry 0x1e0=0x%x 0xF0=0x%x\n", r32(0x1e0), r32(0xf0));

  { uint32_t b=r32(0x1e0);
    P("RECOVER: entry 0x1e0=0x%x -> pwroff+pwron\n", b);
    pwroff_run(0x04,0x02); usleep(10000); pwr_seq_run(0x04,0x02);
    P("RECOVER done: 0x1e0=0x%x 0x88=0x%x 0xF0=0x%x\n", r32(0x1e0), r32(0x88), r32(0xf0)); }

  long bsz=0; uint8_t*blob=slurp(blobp,&bsz);
  if(!blob){ P("no blob at %s\n", blobp); ret=-3; goto done; }

  int rc=hwburst_fwdl(g_fwpath);
  if(rc!=0){ P("*** FWDL DID NOT BOOT (STS!=7, 0x1e0=0x%x) -- chip dirty; COLD REPLUG needed.\n", r32(0x1e0));
    free(blob); ret=-4; goto done; }

  replay_ops(blob, bsz, (long)startByte);
  free(blob);

  P("  0x1e0=0x%x RX_FLTR(0xce20)=0x%x 0xF0=0x%x 0x1c060=0x%x\n", r32(0x1e0), r32(0xce20), r32(0xf0), r32(0x1c060));
  P("probing other IN EPs ...\n");
  for(int e=0x83;e<=0x87;e++){ if(e==0x84)continue; uint8_t rb[4096]; int tr=0;
    int erc=libusb_bulk_transfer(dev,e,rb,sizeof rb,&tr,300);
    if(erc==0 && tr>0) P("  EP0x%x: %dB\n",e,tr); else P("  EP0x%x: rc=%d (empty/none)\n",e,erc); }

  tune(channel);
  P("  [attach] ch%-3d 0x1e0=0x%x 0x1c060=0x%x\n", channel, r32(0x1e0), r32(0x1c060));
  A("nativeAttach OK ch=%d 0xF0=0x%x", channel, r32(0xf0));

done:
  (*env)->ReleaseStringUTFChars(env, jfw,   fw);
  (*env)->ReleaseStringUTFChars(env, jblob, blobp);
  if(logp) (*env)->ReleaseStringUTFChars(env, jlog, logp);
  return ret;
}

static uint32_t le32(const uint8_t*b){ return b[0]|(b[1]<<8)|(b[2]<<16)|((uint32_t)b[3]<<24); }

JNIEXPORT jint JNICALL
Java_apk_microspec_Ax56_nativeFrames(JNIEnv*env, jclass cls, jbyteArray jout, jint channel, jint dwell){
  (void)cls;
  if(!dev) return -1;
  struct timespec now; clock_gettime(CLOCK_MONOTONIC,&now);
  long el=(now.tv_sec-g_t0.tv_sec)*1000+(now.tv_nsec-g_t0.tv_nsec)/1000000;
  if(channel!=g_tuned || el>=dwell) tune(channel);

  uint8_t rb[16384]; int tr=0;
  int rc=libusb_bulk_transfer(dev,0x84,rb,sizeof rb,&tr,60);
  if(rc==LIBUSB_ERROR_NO_DEVICE) return -2;
  if(rc!=0 || tr<4) return 0;

  jsize cap=(*env)->GetArrayLength(env,jout)/REC;
  jbyte*o=(*env)->GetByteArrayElements(env,jout,NULL);
  if(!o) return 0;
  int n=parse_units(rb,tr,(uint8_t*)o,cap);
  (*env)->ReleaseByteArrayElements(env,jout,o,0);
  return n;
}

static int parse_units(const uint8_t*rb, int tr, uint8_t*o, int cap){
  int n=0, off=0, guard=0;
  while(off+16<=tr && guard++<256){
    uint32_t d0=le32(rb+off);
    int pktsize=d0&0x3fff, shift=(d0>>14)&3, rt=(d0>>24)&0xf, drvsize=(d0>>28)&7, rxdlen=((d0>>31)&1)?32:16;
    if(pktsize==0) break;
    int foff=off+rxdlen+drvsize*8+shift;
    if(rt==1){
      int po=foff;
      if(po+8<=tr){
        uint32_t iw0=le32(rb+po), iw1=le32(rb+po+4);
        int usr=iw0&0xf, rxcnt=(iw0>>29)&1, plcp=((iw1>>16)&0xff)<<3;
        int hs=po+8+usr*4+((usr&1)?4:0)+(rxcnt?96:0)+plcp;
        if(hs+8<=tr){
          uint32_t hw0=le32(rb+hs), hw1=le32(rb+hs+4);
          int valid=(hw0>>7)&1, rA=hw1&0xff, rB=(hw1>>8)&0xff, raw=rA>rB?rA:rB;
          if(valid && raw){ g_sig=(raw>>1)-110; g_have_sig=1; }
        }
      }
    } else if(rt==0 && pktsize>=24 && foff+pktsize<=tr && n<cap){
      uint8_t*r=o+n*REC;
      uint8_t fc0=rb[foff], fc1=rb[foff+1];
      int typ=(fc0>>2)&3, sub=(fc0>>4)&0xf, toDS=fc1&1, fromDS=(fc1>>1)&1;
      r[0]=(uint8_t)(g_have_sig ? g_sig : 127);
      r[1]=(uint8_t)typ;
      r[2]=(uint8_t)sub;
      memcpy(r+3, rb+foff+4, 6);
      memcpy(r+9, rb+foff+10, 6);
      memcpy(r+15, rb+foff+16, 6);
      int kind=0, bsel=2;
      if(typ==0){ bsel=2; kind=(sub==8||sub==5)?1:0; }
      else if(typ==2){ if(toDS&&!fromDS){bsel=0;kind=0;} else if(!toDS&&fromDS){bsel=1;kind=1;} else {bsel=2;kind=0;} }
      else { bsel=0; kind=0; }
      r[21]=(uint8_t)kind;
      r[22]=(uint8_t)bsel;
      int sl=0;
      if(typ==0 && (sub==8||sub==5||sub==4)){
        int p=foff+((sub==4)?24:36), end=foff+pktsize;
        while(p+2<=end){ int tag=rb[p], ln=rb[p+1];
          if(p+2+ln>end) break;
          if(tag==0){ sl=ln>32?32:ln; for(int i=0;i<sl;i++){ uint8_t ch=rb[p+2+i]; r[24+i]=(ch>=0x20&&ch<0x7f)?ch:(uint8_t)'?'; } break; }
          p+=2+ln; }
      }
      r[23]=(uint8_t)sl;
      n++;
    }
    int unit=rxdlen+drvsize*8+shift+pktsize; unit=(unit+7)&~7; off+=unit;
  }
  return n;
}

JNIEXPORT jint JNICALL
Java_apk_microspec_Ax56_nativeTx(JNIEnv*env, jclass cls, jbyteArray jframe, jint reps, jint channel){
  (void)cls;
  if(!dev) return -1;
  if(channel>0 && channel!=g_tuned) tune(channel);
  jsize fl=(*env)->GetArrayLength(env,jframe);
  if(fl<10 || fl>256) return -3;
  jbyte*fb=(*env)->GetByteArrayElements(env,jframe,NULL);
  if(!fb) return -1;
  if(g_tx_cal_ch!=g_tuned){
    initcal(); iqk_chain(0); iqk_chain(1); tssi_live(); dpk_live_run();
    g_tx_cal_ch=g_tuned;
    A("nativeTx calibrated ch=%d", g_tuned);
  }
  uint8_t pkt[320]; memcpy(pkt,TXD48,48);
  memcpy(pkt+48, fb, fl);
  (*env)->ReleaseByteArrayElements(env,jframe,fb,JNI_ABORT);
  pkt[8]=(uint8_t)(fl&0xff); pkt[9]=(uint8_t)((fl>>8)&0xff);
  int plen=48+(int)fl;
  if(reps<1) reps=1; if(reps>256) reps=256;
  int txok=0;
  for(int k=0;k<reps;k++){ int tr=0; int rc=libusb_bulk_transfer(dev,0x05,pkt,plen,&tr,100);
    if(rc==LIBUSB_ERROR_NO_DEVICE) return txok>0?txok:-2;
    if(rc==0) txok++; else libusb_clear_halt(dev,0x05); }
  A("nativeTx fl=%d reps=%d txok=%d ch=%d", (int)fl, reps, txok, g_tuned);
  return txok;
}

JNIEXPORT void JNICALL
Java_apk_microspec_Ax56_nativeDetach(JNIEnv*env, jclass cls){
  (void)env; (void)cls;
  if(dev){ libusb_release_interface(dev,0); libusb_close(dev); dev=NULL; }
  libusb_exit(NULL);
  g_txfd = -1;
  g_tuned = -1;
  g_tx_cal_ch = -1;
  A("nativeDetach");
}
