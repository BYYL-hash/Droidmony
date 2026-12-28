#pragma once
struct ARect{ int l,t,r,b; };

// HarmonyOS reports rectangles on its fixed physical panel. Only Android's surface turns.
struct Viewport {
  int w,h,rotation,transform;
  double scale,left,top;
  void fit(int panelW,int panelH,int surfaceW,int surfaceH,int r){
    // Display.getRotation() counts counterclockwise turns from panel to surface; ANativeWindowTransform counts clockwise.
    const int tr[]={0,7,3,4};
    w=panelW; h=panelH; rotation=r&3; transform=tr[rotation];
    int width=rotation&1?h:w,height=rotation&1?w:h;
    double sx=(double)surfaceW/width,sy=(double)surfaceH/height;
    scale=sx<sy?sx:sy; left=(surfaceW-width*scale)/2; top=(surfaceH-height*scale)/2;
  }
  ARect place(ARect d)const{
    switch(rotation){
      case 1:d={d.t,w-d.r,d.b,w-d.l}; break;
      case 2:d={w-d.r,h-d.b,w-d.l,h-d.t}; break;
      case 3:d={h-d.b,d.l,h-d.t,d.r}; break;
    }
    // Round shared edges, not widths, so adjacent layers still meet after a resize.
    auto edge=[](double v){ return (int)__builtin_floor(v+.5); };
    return {edge(left+d.l*scale),edge(top+d.t*scale),edge(left+d.r*scale),edge(top+d.b*scale)};
  }
};
