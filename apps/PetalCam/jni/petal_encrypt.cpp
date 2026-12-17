// Build-time: encrypt libpetalhdr.so into [IV||ciphertext] with
// key = SHA256(SALT_A || certSHA256 || SALT_B). Same aes.h/sha256.h as the
// stub, so the two never diverge.  usage: petal_encrypt <in.so> <certsha.bin> <out.bin>
#include "aes.h"
#include "sha256.h"
#include <cstdio>
#include <vector>
#include <random>
static const uint8_t SALT_A[16]={0x9e,0x3f,0xa1,0x27,0x58,0xc4,0x0b,0xd6,0x11,0x7a,0xe2,0x4c,0x83,0x95,0x60,0xff};
static const uint8_t SALT_B[16]={0x2d,0x74,0xbb,0x08,0x5e,0xc1,0x37,0x9a,0x46,0xd3,0x1f,0x8b,0x72,0xa0,0x5d,0xe9};
static std::vector<uint8_t> readf(const char*p){FILE*f=fopen(p,"rb");fseek(f,0,SEEK_END);long n=ftell(f);fseek(f,0,SEEK_SET);std::vector<uint8_t>b(n);fread(b.data(),1,n,f);fclose(f);return b;}
int main(int argc,char**argv){
  if(argc!=4){fprintf(stderr,"usage: %s in.so certsha.bin out.bin\n",argv[0]);return 1;}
  auto so=readf(argv[1]); auto cert=readf(argv[2]);
  petalsha::Ctx c; petalsha::init(c); petalsha::update(c,SALT_A,16); petalsha::update(c,cert.data(),cert.size()); petalsha::update(c,SALT_B,16);
  uint8_t key[32]; petalsha::final(c,key);
  uint8_t iv[16]; std::random_device rd; for(int i=0;i<16;i++)iv[i]=rd()&0xff;
  petalaes::ctr_xor(key,iv,so.data(),so.size());
  FILE*o=fopen(argv[3],"wb"); fwrite(iv,1,16,o); fwrite(so.data(),1,so.size(),o); fclose(o);
  fprintf(stderr,"encrypted %zu bytes -> %s (cert sha %zu bytes)\n",so.size(),argv[3],cert.size());
  return 0;
}
