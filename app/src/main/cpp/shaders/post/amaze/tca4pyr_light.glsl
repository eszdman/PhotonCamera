float light(float x) { return sqrt(max(x,0.)+.0004)+25.*min(x,0.); }
float linearLight(float x) { return x>.02 ? x*x-.0004 : .04*(x-.02); }
