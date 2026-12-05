precision highp float;
precision highp sampler2D;
uniform sampler2D InputBuffer;
out vec3 Output;
const int SHARPSIZE = 5;
uniform float SHARPSIZEKER;
uniform float SHARPSTR;
uniform ivec2 INSIZE;
#import gaussian
void main() {
    ivec2 xy = ivec2(gl_FragCoord.xy);
    vec3 mask = vec3(0.0);
    vec3 cur = (texelFetch(InputBuffer, (xy), 0).rgb);
    float pdfsize = 0.0;
    ivec2 sizeImage = INSIZE;
    for (int i=-SHARPSIZE; i <= SHARPSIZE; ++i){
        float pdf2 = pdf(float(i)/float(SHARPSIZEKER));
        if(i+xy.x >= sizeImage.x || i+xy.x <= 0) continue;
        for (int j=-SHARPSIZE; j <= SHARPSIZE; ++j){
            if(j+xy.y >= sizeImage.y || j+xy.y <= 0) continue;
            float pdfv = pdf(float(j)/float(SHARPSIZEKER))*pdf2;
            mask+=vec3(texelFetch(InputBuffer, (xy+ivec2(i, j)), 0).rgb)*pdfv;
            pdfsize+=pdfv;
        }
    }
    mask/=pdfsize;
    mask = cur-mask;

    cur+=(mask.r+mask.g+mask.b)*(float(SHARPSTR)/3.0);
    Output = clamp(cur,0.0,1.0);
}
