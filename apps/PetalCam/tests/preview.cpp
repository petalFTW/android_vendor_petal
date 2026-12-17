#include "petalhdr.cpp"
#include <cassert>
int main(){
    constexpr int w=256,h=128;
    std::vector<uint8_t> a(w*h*4,255),b=a,out=a;
    for(int i=0;i<w*h;i++)for(int c=0;c<3;c++){
        a[4*i+c]=i<w*h/2?50:210-c*12;
        b[4*i+c]=i<w*h/2?15:180;
    }
    PreviewTone t;
    t.fit(a.data(),w,h,b.data(),w,h);
    assert(t.active && t.offset[50]<-10 && t.offset[198]<0 && t.tint[0]<0);
    for(int i=1;i<256;i++)assert(t.offset[i]<=0 && t.offset[i]>=t.offset[i-1]-1);
    assert(!t.offset[0] && !t.offset[240]);
    finish_rgba(a.data(),out.data(),w,h,1,&t);
    assert(out[4*w+8]==26);
    PreviewTone invalid;
    invalid.fit(a.data(),w,h,nullptr,0,0);
    assert(!invalid.active);
    std::fill(b.begin(),b.end(),0);
    invalid.fit(a.data(),w,h,b.data(),w,h);
    assert(!invalid.active);
    puts("Preview tone passed");
}
