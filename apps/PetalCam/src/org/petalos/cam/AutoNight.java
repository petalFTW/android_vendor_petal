package org.petalos.cam;

// Main-thread exposure gate. ISO times seconds approximates scene darkness
// for a fixed-aperture camera. Separate exit threshold prevents flapping.
final class AutoNight {
    private long since=-1, last=-1;
    void reset(){since=last=-1;}
    boolean change(boolean active,int iso,long exposureNs,float speed,long now){
        if(last>=0 && now-last>400) since=-1;
        last=now;
        double dose=iso*(exposureNs/1e9);
        boolean candidate=iso>0 && exposureNs>0 && (active
                ? dose<4.0 : dose>=8.0 && iso>=250 && speed<0.32f);
        if(!candidate){since=-1;return false;}
        if(since<0) since=now;
        if(now-since<(active?950:550))return false;
        reset();
        return true;
    }
}
