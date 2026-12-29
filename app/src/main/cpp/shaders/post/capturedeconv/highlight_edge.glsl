// A recovered highlight can be far above nominal white but below the WB
// ceiling. Suppress dark-side ringing there without masking bright texture.
float recoveredEdgeWeight(float ceiling, float center, float peakDelta) {
    if (ceiling <= 1.0) return 1.0;
    float scale = max(center, 0.1);
    return 1.0 - smoothstep(0.85, 1.05, center + peakDelta)
               * smoothstep(0.40 * scale, 1.35 * scale, peakDelta);
}
