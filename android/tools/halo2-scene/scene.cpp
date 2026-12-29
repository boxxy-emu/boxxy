/*
 * The backup picture for Halo 2's lower screen outside a level (Halo2Scene.kt),
 * for when the ship and sky of the game's menu cannot be read from the disc: a
 * city at night, in the menu's colours.  Drawn here from scratch; nothing is
 * taken from the game.  Two layers: back, and mist (tiles sideways).
 * Run render.sh after a change; it writes the app's images.
 */
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <thread>
#include <vector>
#include <algorithm>
using namespace std; typedef float F;
struct V{F x,y,z;}; 
V operator+(V a,V b){return{a.x+b.x,a.y+b.y,a.z+b.z};} V operator-(V a,V b){return{a.x-b.x,a.y-b.y,a.z-b.z};} V operator*(V a,F s){return{a.x*s,a.y*s,a.z*s};} V operator*(V a,V b){return{a.x*b.x,a.y*b.y,a.z*b.z};}
F dot(V a,V b){return a.x*b.x+a.y*b.y+a.z*b.z;} F len(V a){return sqrtf(dot(a,a));} V norm(V a){return a*(1/len(a));} V cross(V a,V b){return{a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x};}
F cl(F v,F a=0,F b=1){return v<a?a:v>b?b:v;} F mix(F a,F b,F t){return a+(b-a)*t;} V mix(V a,V b,F t){return a+(b-a)*t;} F ss(F a,F b,F x){x=cl((x-a)/(b-a));return x*x*(3-2*x);}
F fr(F x){return x-floorf(x);} F h2(F x,F y){F a=fr(x*.1031f),b=fr(y*.1030f),c=fr(x*.0973f);F d=a*(b+33.33f)+b*(c+33.33f)+c*(a+33.33f);a+=d;b+=d;c+=d;return fr((a+b)*c);}
F ns(F x,F y){F i=floorf(x),j=floorf(y),f=x-i,g=y-j;f=f*f*(3-2*f);g=g*g*(3-2*g);return mix(mix(h2(i,j),h2(i+1,j),f),mix(h2(i,j+1),h2(i+1,j+1),f),g);}
F fbm(F x,F y,int o=6){F s=0,a=.5;for(int i=0;i<o;i++){s+=a*ns(x,y);F X=x*1.6f-y*1.2f+17;y=x*1.2f+y*1.6f+9;x=X;a*=.5;}return s;}
const V SKYT={.055f,.070f,.150f},SKYH={.165f,.205f,.385f},FOG={.130f,.165f,.320f};
V sky(F u,F v){ // v: 0 top, 1 bottom; the horizon at .66
  F t=cl(v/.76f); V c=mix(SKYT,SKYH,t*t);
  F n=fbm(u*2.6f+3,v*7.5f+1),n2=fbm(u*6+9,v*15+4,5);
  c=mix(c,V{.040f,.050f,.110f},ss(.46f,.72f,n)*.75f*(1-.4f*t)); c=c+V{.05f,.065f,.12f}*(ss(.5f,.8f,n2)*.7f*(1-fabsf(v-.38f)));
  c=c+V{.10f,.13f,.23f}*expf(-((u-.60f)*(u-.60f)/.06f+(v-.70f)*(v-.70f)/.020f))*.9f; return c; }
struct Px{F r,g,b,a;};
V city(F u,F v,F asp){ // towers in rows, each further one more in the haze
  V c=sky(u,v); const F hor=.765f;
  if(v>hor){ F d=(v-hor)/(1-hor); V w=mix(V{.105f,.132f,.262f},V{.022f,.028f,.060f},powf(cl(d*1.25f),.5f)); F rip=fbm(u*mix(46,9,powf(d,.6f)),260*powf(d,.55f)*.35f+d*18,5); w=w*(.82f+.36f*rip);
    F ref=expf(-(u-.60f)*(u-.60f)/.012f)*(1-d); w=w+V{.05f,.065f,.12f}*(ref*rip*1.4f); c=w; }
  // the tether, rising out of the city
  F tx=.865f, wd=.0032f+.0065f*cl((v-.36f)/.40f)*cl((v-.36f)/.40f); if(fabsf(u-tx)<wd&&v<hor){V k=mix(V{.045f,.055f,.115f},FOG,.25f+.35f*cl(v/.76f)); c=mix(c,k*(1+.5f*(u-tx)/wd*.6f),.9f);}
  for(int L=0;L<5;L++){ F dep=L/4.f,w=mix(.013f,.034f,dep),base=hor+mix(.002f,.052f,dep*dep),mh=mix(.055f,.165f,dep);
    for(int o=-1;o<=1;o++){ F i=floorf(u/w+L*.37f)+o,r1=h2(i,L*7+1),r2=h2(i,L*7+2),r3=h2(i,L*7+3);
      F cx=(i+.5f-L*.37f+(r1-.5f)*.5f)*w,hw=w*mix(.30f,.62f,r2); F pk=.42f+.95f*expf(-(cx-.86f)*(cx-.86f)/.030f)+.40f*expf(-(cx-.12f)*(cx-.12f)/.02f);
      F hh=mh*pk*mix(.25f,1,r3*r3); F top=base-hh; F x=(u-cx)/hw; if(fabsf(x)>1||v>base) continue;
      F cut=0; if(r1>.72f) cut=hh*.22f*(x*.5f+.5f); else if(r1<.22f) cut=fabsf(x)>.45f?hh*.20f:0; bool in=v>top+cut; if(!in&&r2>.8f&&fabsf(x)<.05f&&v>top-hh*.28f) in=true;
      if(!in) continue;
      V k=mix(FOG*1.05f,V{.020f,.025f,.055f},powf(dep,.75f)*.96f+.02f); k=k*(x<-.15f?1.18f:.92f);
      F fy=cl((v-top)/(hh+.001f)); k=mix(k,FOG*mix(1.1f,.75f,dep),ss(.35f,1.05f,fy)*mix(.85f,.55f,dep));
      F gx=floorf((u-cx)/.0023f),gy=floorf(v/.0042f); if(L>1&&h2(gx+i*31,gy+L*57)>.955f&&fabsf(fr((u-cx)/.0023f)-.5f)<.33f&&fabsf(fr(v/.0042f)-.5f)<.28f) k=k+V{.26f,.34f,.52f}*mix(.4f,.8f,h2(gx,gy+i));
      c=k; } }
  F band=expf(-(v-hor-.03f)*(v-hor-.03f)/.0011f); c=mix(c,FOG*1.05f,band*.55f*(.55f+.9f*fbm(u*5,v*22,4)));
  return c; }
int W,H,S; vector<Px> A;
template<class G> void draw(const char*fn,bool alpha,G g){ A.assign(W*H,{0,0,0,0}); vector<thread> T; int N=max(2u,thread::hardware_concurrency()-2);
  for(int k=0;k<N;k++)T.emplace_back([&,k]{for(int y=k;y<H;y+=N)for(int x=0;x<W;x++){Px s={0,0,0,0};for(int j=0;j<S;j++)for(int i=0;i<S;i++){Px p=g((x+(i+.5f)/S)/W,(y+(j+.5f)/S)/H);s.r+=p.r*p.a;s.g+=p.g*p.a;s.b+=p.b*p.a;s.a+=p.a;}F n=1.f/(S*S);F a=s.a*n;F d=s.a>0?1/s.a:0;A[y*W+x]={s.r*d,s.g*d,s.b*d,a};}});
  for(auto&t:T)t.join();
  FILE*f=fopen(fn,"wb"); // PAM
  fprintf(f,"P7\nWIDTH %d\nHEIGHT %d\nDEPTH 4\nMAXVAL 255\nTUPLTYPE RGB_ALPHA\nENDHDR\n",W,H);
  for(int y=0;y<H;y++)for(int x=0;x<W;x++){Px p=A[y*W+x];F di=(h2(x,y)-.5f);auto q=[&](F v){v=powf(max(0.f,v),1/1.12f);return(unsigned char)cl(v*255+.5f+di,0,255);};unsigned char b[4]={q(p.r),q(p.g),q(p.b),(unsigned char)cl(p.a*255+.5f,0,255)};fwrite(b,1,4,f);}
  fclose(f);}
int main(int c,char**v){W=atoi(v[1]);H=atoi(v[2]);S=atoi(v[3]);F asp=(F)W/H;
  draw("back.pam",false,[&](F u,F v){V k=city(u,v,asp);return Px{k.x,k.y,k.z,1};});
  W/=2; H/=4; S=1;
  draw("mist.pam",true,[&](F u,F v){auto m=[&](F x){return fbm(x*4+40,v*3.2f+5,6);};F n=mix(m(u),m(u-1),ss(0,1,u));  // meets itself at the edges
    return Px{.150f,.190f,.360f,ss(.42f,.80f,n)*ss(0,.4f,v)*ss(1,.6f,v)};});}
