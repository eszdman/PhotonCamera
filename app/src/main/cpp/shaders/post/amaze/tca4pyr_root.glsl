// Signed continuation keeps the derivative finite at and below black.
#define TCA4PYR
float encode(float x) {
    float t = tile.rootToe;
    return x > 0.0 ? sqrt(x + t) : sqrt(t) + x / (2.0 * sqrt(t));
}
float decode(float y) {
    float r = sqrt(tile.rootToe);
    return y > r ? y*y - tile.rootToe : 2.0 * r * (y - r);
}
