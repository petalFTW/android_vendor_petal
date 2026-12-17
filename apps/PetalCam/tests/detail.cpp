#include "petalhdr.cpp"
#include <random>
int main(){
for(int prof:{0,1})for(int n:{1,4}){
 std::mt19937 rng(42);std::normal_distribution<> noise(0,12);
 std::vector<Dng> f(n);int W=1536,H=1024;
 for(auto& d:f){d.width=d.fullW=W;d.height=H;d.contiguous=false;d.copy.resize(W*H);if(prof)d.noiseO=144.f/(1023*1023);
 for(int y=0;y<H;y++)for(int x=0;x<W;x++)d.copy[y*W+x]=round(150+((x/63+y/75)%2)*80+((x/4)%2?6:-6)+noise(rng));}
 auto p=merge(f,0);double s=0,amp=0;int k=0;
 for(int y=0;y<H;y++)for(int x=0;x<W;x++){if(x%63<10||x%63>52||y%75<10||y%75>64)continue; double e=p.p[Dng::pos(x,y)][y/2*(W/2)+x/2]*1023-150-((x/63+y/75)%2)*80;amp+=e*((x/4)%2?1:-1);s+=e*e;k++;}
 if(amp/k<4.7)return 2; printf("amplitude %.2f ",amp/k);printf("profile %d frames %d merged %d rms %.2f\n",prof,n,p.frames,sqrt(s/k));}
 std::vector<Dng> f(2);std::mt19937 rng(42);std::normal_distribution<> noise(0,12);
 for(int i=0;i<2;i++){auto& d=f[i];d.width=d.fullW=d.height=512;d.contiguous=false;d.copy.resize(512*512);for(int y=0;y<512;y++)for(int x=0;x<512;x++)d.copy[y*512+x]=round(150+(x>=256?40:0)+i*noise(rng));}
 std::vector<double> scores;int b=sharpest(f,&scores);if(b!=0)return 1; std::swap(f[0],f[1]); if(sharpest(f)!=1)return 1; printf("picked %d scores %g %g\n",b,scores[0],scores[1]);}
