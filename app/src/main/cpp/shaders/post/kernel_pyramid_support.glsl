float textureSupport(float evidence) {
    float odds = pow(evidence / .31, 4.);
    return odds / (1. + odds);
}
