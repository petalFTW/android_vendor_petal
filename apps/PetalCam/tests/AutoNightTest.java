package org.petalos.cam;
public class AutoNightTest {
    static boolean feed(boolean active,int iso,long ns,float shake,int duration){
        AutoNight a=new AutoNight();
        for(int i=0;i<=duration;i+=100) if(a.change(active,iso,ns,shake,i))return true;
        return false;
    }
    public static void main(String[] args){
        assert feed(false,715,33000000,0.05f,600);
        assert feed(false,342,49000000,0.05f,600);
        assert !feed(false,715,33000000,0.05f,500);
        assert !feed(false,715,33000000,0.4f,2000);
        assert !feed(false,100,8000000,0.05f,5000);
        assert !feed(true,400,15000000,0.05f,5000);
        assert feed(true,100,8000000,0.05f,1000);
        assert !feed(true,100,8000000,0.05f,900);
        assert !feed(true,0,0,0,3000);
        System.out.println("Auto Night gate passed");
    }
}
