#include "petalhdr.cpp"
#include <cassert>
int main(){
    constexpr int w=32,h=12,k=4*(6*w+12);
    std::vector<uint8_t> a(w*h*4,255), b=a;
    auto flat=[&](int r,int g,int blue,int flags=1){
        for(int i=0;i<w*h;i++){
            a[i*4]=r;a[i*4+1]=g;a[i*4+2]=blue;
        }
        finish_rgba(a.data(),b.data(),w,h,flags);
    };
    flat(193,112,82);
    auto y=[](const uint8_t* p){return (77*p[0]+150*p[1]+29*p[2])>>8;};
    assert(std::abs(y(&a[k])-y(&b[k]))<=1 && b[k]-b[k+2]>130);
    printf("Orange %d %d %d\n",b[k],b[k+1],b[k+2]);
    flat(193,112,82,5);assert(a==b);
    flat(230,225,222);assert(a==b);
    flat(130,130,130);assert(a==b);
    for(int i=0;i<w*h;i++)for(int c=0;c<3;c++)
        a[i*4+c]=std::clamp(135+25*(i%w-12),110,210);
    finish_rgba(a.data(),b.data(),w,h,1);
    assert(b[k]<135 && b[k]>=110);
    for(int x=1;x<w;x++)assert(b[4*(6*w+x)]>=b[4*(6*w+x-1)]);
    puts("Colour and transition passed");
}
