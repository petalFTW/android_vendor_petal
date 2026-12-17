#include "petalhdr.cpp"
#include <cassert>
int main(){
    init_luts();
    for(bool night:{false,true}) for(bool big:{false,true}){
        std::vector<Dng> frames(1);
        auto& d=frames[0];
        d.width=d.fullW=518; d.height=386; d.contiguous=false;
        d.copy.resize(d.width*d.height);
        for(int y=0;y<d.height;y++)for(int x=0;x<d.width;x++)
            d.copy[y*d.width+x]=x<259?80:600;
        auto p=merge(frames,0,night);
        refine_black(p,d);
        std::vector<uint8_t> image;
        int w=0,h=0;
        if(big) render_superpixel(p,d,nullptr,0,0,image,w,h,night);
        else render_full(p,d,nullptr,0,0,image,w,h,night);
        assert(w==d.width/(big?2:1) && h==d.height/(big?2:1));
        assert(image.size()==size_t(4*w*h));
        for(size_t i=3;i<image.size();i+=4) assert(image[i]==255);
        assert(image[4*(w/8)]<image[4*(w-10)]);
        printf("render %dx%d night=%d passed\n",w,h,night);
    }
}
