#include "petalhdr.cpp"
#include <cassert>
int main(){
    init_luts();
    float last=0;
    for(int i=0;i<=8000;i++){
        float x=i*.001f, y=nightShoulder(x);
        assert(y>=last && y<=x+1e-6f && y<.96f);
        if(x<=.28f)assert(x==y);
        last=y;
    }
    for(float x:{0.08f,0.18f,0.5f,1.f,2.f,4.f})
        printf("linear %.2f old %d new %d\n",x,enc(rolloff(x)),enc(nightShoulder(x)));
    assert(enc(nightShoulder(4))>enc(nightShoulder(2)));
    const int w=8,h=8;
    int pattern[w]={40,40,80,100,175,195,215,215};
    std::vector<uint8_t> src(w*h*4,255),out(src.size());
    for(int i=0;i<w*h;i++)for(int c=0;c<3;c++)src[i*4+c]=pattern[i%w];
    finish_rgba(src.data(),out.data(),w,h,1);
    int k=4*(w+3);
    printf("edge %d -> %d\n",src[k+4]-src[k],out[k+4]-out[k]);
    assert(out[k+4]-out[k]>75 && out[k+4]-out[k]<=85);
    for(int x=1;x<w;x++)assert(out[(w+x)*4]>=out[(w+x-1)*4]);
    assert(out[4*(w+1)]==40);
}
