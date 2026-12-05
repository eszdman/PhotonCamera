precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Atlas;
uniform int TileCount;
uniform int Columns;
uniform ivec2 FullSize;
layout(std430,binding=0) buffer Tiles { ivec2 origins[]; };
layout(rgba16f,binding=0) writeonly uniform image2D Output;
void main() {
    ivec2 group=ivec2(gl_WorkGroupID.xy);
    int tile=group.y*Columns+group.x;
    if(tile>=TileCount) return;
    for(int row=0;row<16;row+=8) {
        ivec2 local=ivec2(gl_LocalInvocationID.xy)+ivec2(0,row);
        ivec2 p=origins[tile]+local;
        if(all(lessThan(p,FullSize))) imageStore(Output,p,texelFetch(Atlas,group*16+local,0));
    }
}
