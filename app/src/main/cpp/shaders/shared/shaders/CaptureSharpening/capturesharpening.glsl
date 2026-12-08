precision highp float;
precision highp sampler2D;
uniform sampler2D InputBuffer;
out vec3 Output;
const int SHARPSIZE = 5;
uniform float SHARPSIZEKER;
uniform float SHARPSTR;
uniform ivec2 INSIZE;
// Absolute display-space origin of this band in the full image.
uniform ivec2 u_inOrigin;
#import gaussian
void main() {
    ivec2 local = ivec2(gl_FragCoord.xy);
    ivec2 xy = local + u_inOrigin;
    vec3 mask = vec3(0.0);
    vec3 cur = texelFetch(InputBuffer, local, 0).rgb;
    float pdfsize = 0.0;
    ivec2 sizeImage = INSIZE;
    ivec2 localSize = ivec2(textureSize(InputBuffer, 0)) - 1;
    for (int i=-SHARPSIZE; i <= SHARPSIZE; ++i){
        float pdf2 = pdf(float(i)/float(SHARPSIZEKER));
        if(i+xy.x >= sizeImage.x || i+xy.x <= 0) continue;
        for (int j=-SHARPSIZE; j <= SHARPSIZE; ++j){
            if(j+xy.y >= sizeImage.y || j+xy.y <= 0) continue;
            float pdfv = pdf(float(j)/float(SHARPSIZEKER))*pdf2;
            mask+=vec3(texelFetch(InputBuffer, clamp(local+ivec2(i, j), ivec2(0), localSize), 0).rgb)*pdfv;
            pdfsize+=pdfv;
        }
    }
    mask/=pdfsize;
    mask = cur-mask;

    cur+=(mask.r+mask.g+mask.b)*(float(SHARPSTR)/3.0);
    Output = clamp(cur,0.0,1.0);
}
