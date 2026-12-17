#include "petalhdr.cpp"
#include <cassert>
int main(){
    int w=512,h=384;
    std::vector<uint8_t> in(w*h*4,255), out(in.size());
    for(int y=0;y<h;y++) for(int x=0;x<w;x++)
        for(int c=0;c<3;c++) in[(y*w+x)*4+c]=x<256?38+((x+y)%2)*12:210;
    finish_rgba(in.data(),out.data(),w,h,2);
    assert(in==out);
    finish_rgba(in.data(),out.data(),w,h,1);
    int i=(w+20)*4;
    assert(std::abs(out[i]-out[i+4])<12);
    assert(out[(w+256)*4]==210);
    for(size_t j=3;j<out.size();j+=4)assert(out[j]==255);
    puts("finish passed");
}
