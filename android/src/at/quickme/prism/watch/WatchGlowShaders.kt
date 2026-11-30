// The AGSL shaders of Gemini's glow on Wear OS, as the watch app ships them
// (com.google.android.wearable.assistant 1.41.323.1017526171, from the owner's
// Pixel Watch 3). Each string is copied byte for byte from base.apk's dex
// string table; nothing is edited, not even the comments or the indentation.
// WatchGlow.kt sets their uniforms the way the app does.
//
// The app keeps two copies of most of them (classes.dex and classes2.dex, both
// identical); the file names below give the first. Gemini's own comments call
// the main one "GiBackground".

package at.quickme.prism.watch

// The glow itself ("GiBackground" in Gemini's own comments): a morphing ellipse of the
// theme gradient with a white rim, blurred by a 5-tap quincunx, open or closed.
// Verbatim from the dex string table (base.apk classes.dex string #278).
internal const val GI_BACKGROUND_SHADER = """
// Assumes (0,0) is TOP-LEFT

uniform float2 resolution;
uniform float isClosed;
uniform float fullScreenTransition;
uniform float2 center;
uniform float2 scale;
uniform half4 topColor;
uniform half4 effectiveBottomColor;
uniform half closedFade;
uniform half3 softColor;
uniform half lowerBound;
uniform half softMaxOpacity;
layout(color) uniform half4 whiteColor;
uniform float isTheming;

// Helper method to calculate the glowing shape and edge color
half4 calculateBaseColor(float2 uv, float circleMask) {
    // Calculate the distance field for the current morphed shape
    float2 p_scaled = (uv - center) / scale;
    float ellipseVal = dot(p_scaled, p_scaled);

    // --- GRADIENT BACKGROUND COLOR ---
    // If theming is enabled, interpolate in stages to cleanly blend distinct dynamic hues:
    // - 0% to 60%: backgroundTop with 0% opacity to backgroundTop with 100% opacity
    // - 60% to 80%: blends from backgroundTop (100% opacity) into backgroundBottom (100% opacity)
    // - 80% to 100%: backgroundBottom (100% opacity)
    // Baseline: linear gradient mix based on uv.y
    half t1 = half(clamp(uv.y / 0.6, 0.0, 1.0));
    half t2 = half(clamp((uv.y - 0.6) / 0.2, 0.0, 1.0));
    half4 topColorZero = half4(topColor.rgb, 0.0);
    half4 topColorFull = half4(topColor.rgb, 1.0);
    half4 bottomColorFull = half4(effectiveBottomColor.rgb, 1.0);
    half4 steppedColor = mix(mix(topColorZero, topColorFull, t1), bottomColorFull, t2);
    half4 linearColor = mix(topColor, effectiveBottomColor, uv.y);
    half4 baseColor = mix(linearColor, steppedColor, isTheming);

    // we start fading at 1.0 to keep the interior solid.
    half shape_lower =  1.0;
    // Position on ellipse: 0 at top/sides, 1 at bottom-center
    half positionT = half(smoothstep(-1.0, 1.0, p_scaled.y));

    // Continuous radiant core fill: active when theming is enabled to eliminate center hollowness.
    // Driven by the distance field (brightest at the center, falling off outwards) so the interior
    // reads as volumetric light rather than a flat surface with a lit rim.
    half coreGlow = half(1.0 - smoothstep(-0.50, 1.20, ellipseVal)) * half(0.42) * half(isTheming);
    // Bias towards a color brighter than the gradient itself; mixing towards effectiveBottomColor
    // would only pull the ramp towards its own endpoint and could not add light.
    baseColor.rgb = mix(baseColor.rgb, softColor, coreGlow);
    // Dampen the vertical position strongly on the sides (dampening weight of 0.8) to make sides very blurry/soft
    half effectivePositionT = positionT * (half(1.0) - half(smoothstep(0.0, 1.5, abs(p_scaled.x))) * half(0.8));

    // Edge tightness factor: 1.0 at horizontal center (x=0) for both top and bottom, and fades to soft on the sides
    half horizontalCenterT = half(1.0) - half(smoothstep(0.0, 1.2, abs(p_scaled.x))) * half(0.85);
    half edgeTightnessT = mix(horizontalCenterT * half(0.70), horizontalCenterT, positionT);

    // Defines where the base shape fades out.
    // Softer top and sides (4.20), clean and sharp bottom (1.25) driven vertically by effectivePositionT
    half shapeMaskLimitOpen = mix(half(4.20), half(1.25), effectivePositionT);
    half shapeMaskLimit = mix(shapeMaskLimitOpen, half(1.3), isClosed);
    half shapeMask = 1.0 - half(smoothstep(float(shape_lower), float(shapeMaskLimit), ellipseVal));

    // Defines where the glow effect fades out.
    // Softer top and sides (4.50), clean and sharp bottom (1.35) driven vertically by effectivePositionT
    half glowShapeMaskLimitOpen = mix(half(4.50), half(1.35), effectivePositionT);
    half glowShapeMaskLimit = mix(glowShapeMaskLimitOpen, half(1.4), isClosed);
    half glowShapeMask = 1.0 - half(smoothstep(1.0, float(glowShapeMaskLimit), ellipseVal));

    // Colors (baseColor is assumed to be defined globally)
    half3 brightColor = whiteColor.rgb;

    // --- CONSTANT THICKNESS EDGE FIX ---
    half scale_factor = half(0.25 / scale.y);

    // Cleaner top white bleed (0.22) and blended bottom bleed (0.16) driven by edgeTightnessT
    half blurScaleOpen = mix(half(0.22), half(0.16), edgeTightnessT);
    // Reaches minimum at positionT = 0.8 to account for shape being shifted down
    // Uses edgeTightnessT so it also widens at the sides in closed state
    half blurScaleClosed = mix(half(1.0), half(0.6), half(smoothstep(0.0, 0.8, float(effectivePositionT))));
    half blurScale = mix(blurScaleOpen, blurScaleClosed, isClosed);

    // Extend inner limit when theming is enabled for smooth edge blending (multiplier 2.0 vs baseline 1.0)
    half innerLimitMultiplier = mix(half(1.0), half(2.0), half(isTheming));
    half inner_limit = 1.0 - blurScale * scale_factor * mix(innerLimitMultiplier, half(1.0), isClosed);
    // outer_limit defines where the white edge fade ends.
    // Clean top outer limit (2.60) and tighter bottom limit (1.50) mapped via edgeTightnessT
    half outer_limit_open = mix(half(2.60), half(1.50), edgeTightnessT);
    half outer_limit = mix(outer_limit_open, half(2.5), isClosed);

    half edgeFactor = half(smoothstep(float(inner_limit), 1.0, ellipseVal) * (1.0 - smoothstep(1.0, float(outer_limit), ellipseVal)));
    // Controls the thickness/intensity falloff of the edge.
    // Lowered exponents for softer and more glowing visual falloff (blended bottom to 1.1)
    half edgeExpOpen = mix(half(0.75), half(1.1), edgeTightnessT);
    half edgeExpClosed = mix(half(0.3), half(1.0), effectivePositionT);
    half edgeExp = mix(edgeExpOpen, edgeExpClosed, isClosed);
    edgeFactor = pow(edgeFactor, edgeExp);

    // Dim the white edge on the sides to make it less strong and more blended
    half sideDim = mix(half(1.0), half(0.6), half(smoothstep(0.3, 1.2, abs(p_scaled.x))));
    // Open state peaks at 0.6 and dims towards bottom and top, and also dims on sides.
    half edgeWeightOpen = (mix(half(0.2), half(0.85), half(smoothstep(0.0, 0.6, float(edgeTightnessT)))) * sideDim) * half(0.42);
    half edgeWeightClosed = mix(half(0.1), half(1.2), effectivePositionT);
    half edgeWeight = mix(edgeWeightOpen, edgeWeightClosed, isClosed);
    half whiteFactor = edgeFactor * edgeWeight;

    // Open state starts fading at the top (0.0) to prevent hard clipping at the box edge.
    half baseAlphaOpen = half(smoothstep(-0.2, 0.6, uv.y));
    // Fades from 0.0 at top to 1.0 at uv.y = 0.9.
    half baseAlphaClosed = half(smoothstep(0.0, 0.9, uv.y));
    half baseAlpha = mix(baseAlphaOpen * half(0.8), baseAlphaClosed * half(0.8), isClosed);
    // Transparency of the white edge based on vertical position.
    // Open: scales linearly with positionT up to a peak of 0.546.
    half whiteAlphaOpen = positionT * half(0.846);
    // Closed: apply a mild fade so it's dimmer at the top but not gone.
    half whiteAlpha = mix(whiteAlphaOpen, half(smoothstep(-0.5, 1.0, uv.y)) * half(0.9), isClosed);

    // --- INDEPENDENT LAYERING ---

    // Opacity of the base shape (combines blur, fade, and device circle mask, modulated by color alpha)
    half baseOpacity = shapeMask * baseAlpha * half(circleMask) * mix(half(0.9), half(0.7), isClosed) * baseColor.a;

    // Opacity of the bright edge
    // Uses glowShapeMask instead of shapeMask to keep consistency
    // Opacity of the bright edge.
    // Scaled by closedFade when closed.
    // Overall multiplier goes from 1.2 (open) to 0.25 (closed).
    half whiteOpacity = whiteFactor * whiteAlpha * half(circleMask) * glowShapeMask * closedFade * mix(half(1.2), half(0.25), isClosed);

    // --- SOFT BLEND ELLIPSE ---
    // Soft edge falloff for the ellipse shape, matching the base shape's boundary (1.3).
    half softMask = 1.0 - half(smoothstep(1.0, 1.3, ellipseVal));
    // Vertical gradient for the soft blend: fades out earlier when closed to ensure it blends out before the top of the base shape.
    half x = half(smoothstep(float(lowerBound), 1.0, p_scaled.y));
    half x2 = x * x;
    half softGradient = x2 * softMaxOpacity;
    half softOpacity = softMask * softGradient * half(circleMask);

    // Step 1: Start with the base pill shape
    half3 color = baseColor.rgb;
    half alpha = baseOpacity;

    // Step 2: Layer the soft blend on top using Overlay blend mode
    half3 blendedColor = mix(2.0 * color * softColor, 1.0 - 2.0 * (1.0 - color) * (1.0 - softColor), step(half3(0.5), color));
    color = mix(color, blendedColor, softOpacity);
    alpha = max(alpha, softOpacity);

    // Step 3: Layer the white edge on top of all
    half whiteBlend = min(whiteOpacity * half(2.0), half(1.0));
    color = mix(color, brightColor, whiteBlend);
    alpha = max(alpha, whiteBlend);

    // Fade to black based on fullScreenTransition
    color = mix(color, half3(0.0), fullScreenTransition);
    alpha = mix(alpha, half(1.0), fullScreenTransition);

    return half4(color * alpha, alpha);
}

half4 applyBlur(float2 uv, float2 fragCoord) {
    // Calculate the size of a single pixel step in UV space.
    float2 pixelSizeUV = 1.0 / resolution.xy;

    // Progressive blur: blurrier at the top and sides, sharper at the bottom-center.
    // 5-sample quincunx pattern for balanced blur with ~3.4x less GPU cost.
    half centerBottomT = half(smoothstep(0.0, 0.8, uv.y) * (1.0 - smoothstep(0.0, 0.4, abs(uv.x - 0.5))));
    half progressiveBlurOpen = mix(half(12.0), half(3.0), centerBottomT);
    half progressiveBlurClosed = mix(half(3.0), half(1.5), half(uv.y));
    half stepMul = mix(progressiveBlurOpen, progressiveBlurClosed, half(isClosed));

    float2 dx = float2(float(stepMul) * pixelSizeUV.x, 0.0);
    float2 dy = float2(0.0, float(stepMul) * pixelSizeUV.y);

    // Center sample (weight 1.0)
    float cm = 1.0 - smoothstep(0.58, 0.75, length(uv - 0.5));
    half4 acc = calculateBaseColor(uv, cm);

    // Cardinal neighbors (weight = exp(-0.5) = 0.607 each)
    half w = half(0.607);
    float2 sr = uv + dx;
    acc += calculateBaseColor(sr, 1.0 - smoothstep(0.58, 0.75, length(sr - 0.5))) * w;
    float2 sl = uv - dx;
    acc += calculateBaseColor(sl, 1.0 - smoothstep(0.58, 0.75, length(sl - 0.5))) * w;
    float2 sd = uv + dy;
    acc += calculateBaseColor(sd, 1.0 - smoothstep(0.58, 0.75, length(sd - 0.5))) * w;
    float2 su = uv - dy;
    acc += calculateBaseColor(su, 1.0 - smoothstep(0.58, 0.75, length(su - 0.5))) * w;

    // Total weight: 1.0 + 4 * 0.607 = 3.428
    return acc / half(3.428);
}

half4 main(in float2 fragCoord) {
    if (resolution.x <= 0.0 || resolution.y <= 0.0) {
        return half4(0.0);
    }
    float2 uv = fragCoord / resolution.xy;
    return applyBlur(uv, fragCoord);
}
"""

// The listening/processing waves: two sine-edged layers inside the ellipse, their
// amplitude from the mic, the listening gradient or (processing) the four-colour LUT.
// Verbatim from the dex string table (base.apk classes.dex string #277).
internal const val GI_WAVES_SHADER = """
// Assumes (0,0) is TOP-LEFT

uniform float2 resolution;
uniform float iTime;         // Monotonic time for constant scroll animations
uniform float phaseTime;     // Continuous accumulated speed-aware time for wave animations
uniform half isProcessing;
uniform half audioBoost;
uniform float currentAmp1;
uniform float currentAmp2;
uniform float widthScale;
uniform float wave1CenterX;
uniform float wave2CenterX;

uniform shader iGradient;
uniform float u_lutSize;

uniform float3 listeningGradientTop;
uniform float3 listeningGradientBottom;

const float PI = 3.14159265;

// Wave 1: Smaller wave
const float wave1Frequency = 4.4879895; // 2.0 * PI / 1.40
const float wave1Speed = -0.30;
const float wave1CenterY = 0.794;
const float wave1TroughNarrowness = 0.0;
const float wave1TroughDepthScale = 1.0;

// Wave 2: Larger wave
const float wave2Frequency = 4.4879895; // 2.0 * PI / 1.40
const float wave2Speed = -0.20;
const float wave2CenterY = 0.725;
const float wave2TroughNarrowness = 0.8;
const float wave2TroughDepthScale = 0.5;

// fourC function removed, using iGradient shader instead.

float turbulence(float2 uv, float frequency, float speed, float amplitude, float centerY, float centerX, float troughNarrowness, float troughDepthScale, float edgeBlur) {
    float shiftedX = uv.x - centerX;
    float phase = shiftedX * frequency + phaseTime * speed;

    // Sine wave boundary: centerY + mapped displacement
    float wave  = sin(phase) * amplitude;
    wave = wave > 0.0 ? wave * troughDepthScale : wave;
    float waveY = centerY + wave;

    // Soft edge at the wave boundary (bottom of wave — widened even more for softer look)
    float softEdge = smoothstep(waveY - edgeBlur, waveY + edgeBlur * 2.33, uv.y);

    // Below wave: softEdge→1, mask=1. Above wave: softEdge=0.
    return softEdge;
}

// Max per channel: picks the stronger wave, zero amplification — matte/natural look
float3 blendMax(float3 base, float3 blend) {
    return max(base, blend);
}

float3 blendScreen(float3 base, float3 blend) {
   return 1.0 - (1.0 - base) * (1.0 - blend);
}

half4 main(in float2 fragCoord) {
    if (resolution.x <= 0.0 || resolution.y <= 0.0) {
        return half4(0.0);
    }
    float2 uv = fragCoord / resolution.xy;

    float2 uv_wave = uv;
    uv_wave.x = (uv.x - 0.5) * widthScale + 0.5;

    // Calculate glow mask once (inlined from calculateEllipse)
    const float2 ellipseCenter       = float2(0.5, 0.50);
    const float2 ellipseInverseScale = float2(2.14592275, 2.14132762); // 1.0 / float2(0.466, 0.467)
    float2 p_scaled_ellipse = (uv - ellipseCenter) * ellipseInverseScale;
    float ellipseVal = dot(p_scaled_ellipse, p_scaled_ellipse);
    half shapeMask = 1.0 - half(smoothstep(0.55, 1.45, ellipseVal));
    half verticalFadeEllipse = half(smoothstep(-1.0, 1.0, p_scaled_ellipse.y));
    half glowMask = shapeMask * verticalFadeEllipse;

    float scrollSpeed = 0.04;
    const float uvScale = 0.46153846; // 240.0 / 520.0
    float progress = 11000.0 + uv_wave.x * uvScale - iTime * scrollSpeed;
    const float inverseProgressScale = 0.90909091; // 1.0 / 1.10
    float u = progress * inverseProgressScale;
    float pixelX = u * u_lutSize;
    float3 fourCColor = iGradient.eval(float2(pixelX, 0.5)).rgb;
    float3 fourCLayer = fourCColor * float(glowMask);

    // Decrease wave 1 base Y (pushing it higher) only during listening mode.
    float listeningWave1CenterY = wave1CenterY - 0.1;
    float currentWave1CenterY = mix(listeningWave1CenterY, wave1CenterY, isProcessing);

    float wave1 = turbulence(uv_wave, wave1Frequency, wave1Speed, currentAmp1, currentWave1CenterY, wave1CenterX, wave1TroughNarrowness, wave1TroughDepthScale, 0.30);

    // Decrease wave 2 base Y (pushing it higher) only during listening mode.
    float listeningWave2CenterY = wave2CenterY - 0.1;
    float currentWave2CenterY = mix(listeningWave2CenterY, wave2CenterY, isProcessing);

    float currentWave2TroughNarrowness = mix(0.0, wave2TroughNarrowness, isProcessing);
    float wave2 = turbulence(uv_wave, wave2Frequency, wave2Speed, currentAmp2, currentWave2CenterY, wave2CenterX, currentWave2TroughNarrowness, wave2TroughDepthScale, 0.50);

    // Linear map: uv.y from 0.65 -> 1.0 becomes 0.0 -> 1.0
    half listeningGradientFade = half(clamp((uv.y - 0.65) * 2.857, 0.0, 1.0));

    // Listening gradient layer
    float3 listeningGradient = mix(listeningGradientTop, listeningGradientBottom, listeningGradientFade);

    // Apply ellipse shape to listening colors (reusing glowMask)
    float3 maskedListeningLayer = listeningGradient * float(glowMask);

    // Mix between listening and processing colors based on state
    float3 combinedLayer = mix(maskedListeningLayer, fourCLayer, isProcessing);

    float3 waveLayer1 = combinedLayer * wave1;
    float3 waveLayer2 = combinedLayer * wave2;

    float3 finalLayer = blendScreen(waveLayer1, waveLayer2);

    // Derive final alpha from combined brightness for natural glow transparency
    half rawMax = half(max(finalLayer.r, max(finalLayer.g, finalLayer.b)));
    // Audio-reactive alpha boost: waves are more opaque when audio is louder
    half audioAlpha = mix(mix(half(0.8), half(1.0), audioBoost), half(1.0), isProcessing);
    half finalAlpha = half(smoothstep(0.0, 0.25, float(rawMax))) * audioAlpha;

    return half4(float4(finalLayer, finalAlpha));
}
"""

// The mask the drifting dots are drawn through: the same ellipse, faded, in white.
// Verbatim from the dex string table (base.apk classes.dex string #33698).
internal const val GI_DOTS_MASK_SHADER = """uniform float2 resolution;
uniform float isClosed;
uniform float2 ellipseCenter;
uniform float2 ellipseScale;

half4 main(float2 fragCoord) {
    if (resolution.x <= 0.0 || resolution.y <= 0.0) {
        return half4(0.0);
    }
    float2 uv = fragCoord / resolution.xy;

    // Calculate the distance field
    float2 p_scaled = (uv - ellipseCenter) / ellipseScale;
    float ellipseVal = dot(p_scaled, p_scaled);

    // Fading mask calculation (matching GiBackground shapeMask but starting fade from 0.0 for blended look)
    half shape_lower = 0.9;
    half positionT = half(smoothstep(-1.0, 1.0, p_scaled.y));
    half effectivePositionT = positionT * (half(1.0) - half(smoothstep(0.0, 1.5, abs(p_scaled.x))) * half(0.8));

    half shapeMaskLimitOpen = mix(half(4.20), half(1.25), effectivePositionT);
    half shapeMaskLimit = mix(shapeMaskLimitOpen, half(1.3), isClosed);
    half shapeMask = 1.0 - half(smoothstep(float(shape_lower), float(shapeMaskLimit), ellipseVal));

    // Vertical fade to prevent hard clipping at the top of the box
    half topFadeOpen = half(smoothstep(-0.2, 0.6, uv.y));
    half topFadeClosed = half(smoothstep(0.0, 0.9, uv.y));
    half topFade = mix(topFadeOpen, topFadeClosed, isClosed);

    // Combined mask
    // Fade bottom and bottom sides within the ellipsis edge (starts at 0.5, ends at shapeMaskLimit)
    half bottomEdgeFade = 1.0 - half(smoothstep(0.5, shapeMaskLimit, ellipseVal));
    half bottomFadeWeight = half(smoothstep(-0.2, 0.0, p_scaled.y));
    half bottomFade = mix(half(1.0), bottomEdgeFade, bottomFadeWeight);
    half mask = shapeMask * topFade * bottomFade;

    // White color for the dots
    half3 color = half3(1.0, 1.0, 1.0);

    return half4(color * mask, mask);
}"""

// An elliptical alpha mask (white, alpha falling off between blurBounds.x and .y).
// Verbatim from the dex string table (base.apk classes.dex string #274).
internal const val GI_ELLIPSE_BLUR_MASK_SHADER = """
  uniform float2 resolution;
  uniform half2 invScale;
  uniform half2 blurBounds;

  half4 main(float2 fragCoord) {
      if (any(lessThanEqual(resolution, float2(0.0)))) {
          return half4(1.0, 1.0, 1.0, 1.0);
      }
      float2 uv = fragCoord / resolution;
      half2 p = (half2(uv) - half2(0.5)) * invScale;
      half d = dot(p, p);
      half mask = half(1.0) - smoothstep(blurBounds.x, blurBounds.y, d);
      return half4(1.0, 1.0, 1.0, mask);
  }
"""

// The static glow: a soft gaussian blob low on the screen, top/bottom colour mix.
// Verbatim from the dex string table (base.apk classes.dex string #281).
internal const val GI_STATIC_GLOW_SHADER = """
uniform float2 resolution;

uniform float3 staticColorOffset;
uniform float3 staticColorTopScaled;
uniform float3 staticColorBottomScaled;

float3 calculateStaticGlowShape(
  float2 uv,
  float3 glowBaseColor,
  float2 center,
  float  halfWidth,
  float  topHeight,
  float  bottomHeight) {
    float2 p = uv - center;
    half ryBlend = half(smoothstep(-0.04, 0.04, p.y));
    float ry = mix(topHeight, bottomHeight, float(ryBlend));
    float px = p.x / halfWidth;
    float px2 = px * px;
    float py = p.y / ry - px2 * 0.25;
    float d  = px2 + py * py;
    half glow = half(exp(-d * 2.0));
    half vertGradient = half(smoothstep(0.05, 0.90, uv.y));
    return glowBaseColor * float(glow * vertGradient);
}

float3 staticGlow(float2 uv) {
    float t = smoothstep(0.0, 1.0, uv.y);
    float3 baseLayer2 = mix(staticColorTopScaled, staticColorBottomScaled, t) + staticColorOffset;
    return calculateStaticGlowShape(uv, baseLayer2, float2(0.5, 0.887), 0.3245, 1.20, 0.20);
}

half4 main(in float2 fragCoord) {
    if (resolution.x <= 0.0 || resolution.y <= 0.0) {
        return half4(0.0);
    }
    float2 uv = fragCoord / resolution.xy;
    half3 sg = half3(staticGlow(uv) * 0.8);
    half rawMax = max(sg.r, max(sg.g, sg.b));
    half sgAlpha = half(smoothstep(0.0, 0.25, float(rawMax)));
    return half4(float4(sg, sgAlpha));
}
"""

// The drifting dots (mwz.bf): Google's "EnergyShader" with only its dots
// layer on, white, on a rounded box the size of the glow. The library
// assembles the source at runtime (prv's constructor, from the config
// qnp.d hands it: pqz with a 10 dp rounded box and pqx(-1, prc.b)); this is
// the string that constructor builds, captured by running it from base.apk
// on a JVM, unchanged. inCachedNoiseTexture is declared but never sampled.
internal const val GI_DOTS_SHADER = """
            uniform float inTime;
            uniform float inCenterX;
            uniform float inCenterY;
            uniform float inHeight;
            uniform float inWidth;
            uniform vec4 inCornerRadii;
            uniform float inSpread;
            uniform vec4 inMargins;
            uniform float inScrimAlpha;
            layout(color) uniform vec4 inScrimColor;
            uniform float inOutlineAlpha;
            layout(color) uniform vec4 inOutlineColor;
            uniform float inOutlineStrokeWidth;
            
            uniform half2 inResolution;

            uniform float inDotsAlpha;
            uniform float inDotsMaxRadius;
            uniform float inDotsMinRadius;
            uniform float inDotsBlurRadius;
            layout(color) uniform vec4 inDotsColor;
            uniform float inDotsGridSize;
            uniform float inDotsMoveStrength;
            uniform float inDotsHdrBoost; // copybara: internal

            uniform float inDotsYGradientWeight;
            uniform float inDotsMaskInnerStrokeWidth;
            uniform float inDotsMaskOuterStrokeWidth;
            uniform float inDotsWaveFrequency;
            uniform float inDotsWaveAmplitude;
            uniform float inDotsWaveSpeed;


            uniform vec2 inDotsMotionNoiseScale;
            uniform vec3 inDotsMotionNoiseSpeed;
            uniform vec2 inDotsSizeNoiseScale;
            uniform float inDotsThresholdMin;
            uniform float inDotsThresholdMax;


            uniform float inDotsNoiseRotationSpeed;
            uniform float inDotsNoiseSpatialScale;
            uniform float inDotsNoiseManhattanLimit;

            uniform shader inCachedNoiseTexture;
            
            const float PI = 3.14159265359;
            const float TWO_PI = 6.28318530718;

            // copybara: internal start
            vec3 applyHdrBoost(vec3 color, float hdrBoost) {
                return color * hdrBoost;
            }
            // copybara: internal end

            vec4 normalBlendPreMulti(vec4 back, vec4 front) {
                return front + back * (1.0 - front.a);
            }

            float remap(float value, float inMin, float inMax, float outMin, float outMax) {
                return outMin + (value - inMin) * (outMax - outMin) / (inMax - inMin);
            }

            vec3 remapToVec3(float value, float inMin, float inMax, vec3 outMin, vec3 outMax) {
                return outMin + (value - inMin) * (outMax - outMin) / (inMax - inMin);
            }

            // Modified blurredPanel to not depend on inPanel* uniforms directly
            float calculateBlur(float yFract, float topBlur, float bottomBlur) {
                return mix(topBlur, bottomBlur, yFract);
            }

            float smoothpeak(float v0, float peak, float v1, float v) {
                const float EPS = 0.0001;
                float safe_v0 = min(v0, peak - EPS);
                float safe_v1 = max(v1, peak + EPS);
                float rising = smoothstep(safe_v0, peak, v);
                float falling = 1.0 - smoothstep(peak, safe_v1, v);
                return mix(rising, falling, step(peak, v));
            }
            float sdCircle(in vec2 p, in float r) {
                return length(p) - r;
            }

            mat2 rotate2d(float angle) {
                float s = sin(angle);
                float c = cos(angle);
                return mat2(c, - s, s, c);
            }

            float sdBox(in vec2 p, in vec2 b) {
                vec2 d = abs(p) - b;
                return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0);
            }

            float dots(vec2 p, float r, float blur) {
                float dot = sdBox(p, vec2(r));
                float safeBlur = max(blur, 0.0001);
                dot = 1.0 - smoothstep(- safeBlur, safeBlur, dot);
                return dot;
            }

            float sinWaves(float x) {
                return sin(x * 2.0) + sin((x + 0.2) * 12.0) * 0.12 + sin((x + 13.0) * 2.555) * 0.28;
            }

            float rotatingDistortionMask(vec2 p, vec2 center, float amp, float freq, float speed) {
                float rotationAngle = - inTime * speed;
                mat2 rotationMatrix = rotate2d(rotationAngle);
                vec2 rotatedUv = rotationMatrix * p + center;

                float sinX = sinWaves(rotatedUv.x * freq);
                float sinY = sinWaves(rotatedUv.y * freq);

                float combined = length(vec2(sinX, sinY));
                float remapped = combined / 1.41421356237;  // sqrt(2.0)
                return amp * remapped;
            }

            float yFract(float pY, float sizeY) {
                return saturate(remap(pY, - sizeY / 2.0, sizeY / 2.0, 0.0, 1.0));
            }
            
            vec2 calculateRotation(vec2 p) {
                return p;
            }
            
            vec2 calculateRotationEnergy(vec2 p) {
                return p;
            }
            
            
                    float sdRoundedBox(in vec2 p, in vec2 b, in vec4 r) {
                        r.xy = (p.x > 0.0) ? r.xy : r.zw;
                        r.x = (p.y > 0.0) ? r.x : r.y;
                        vec2 q = abs(p) - b + r.x;
                        return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r.x;
                    }
                
            float calculateShape(vec2 p, vec2 size, vec4 cornerRadius) {
                return sdRoundedBox(calculateRotation(p), size / 2.0, cornerRadius);
            }
            
            float calculateYFloat() {
                return 0;
            }
            
            float calculatePulse() {
                return 1;
            }
            
            half4 calculateBackgroundBlur(half4 inColor, float yFract, float mainSdf, vec4
                panelColor) {
                return inColor;
            }
            
            half4 calculateReveal(half4 finalColor, vec2 fragCoord) {
                return finalColor;
            }
            
            float calculateYFractEnergy(vec2 p, float sizeY) {
                return yFract(p.y, sizeY);
            }
            
            half4 calculatePanel(half4 inColor, float blurredSdfMask, float yFract, float mainSdf,
                vec4 panelColor) {
                return inColor;
            }
            
            half calculatePanelBlurRadius(float yFract) {
                return 0;
            }
            
            vec4 calculateGradientColor(vec2 size, vec2 center, vec2 fragCoord, float yFract, vec4
                innerColor, vec4 outerColor) {
                return vec4(1);
            }

            
            half4 calculateRippleLight(half4 inColor, float ripple, float blurredSdfMask, vec4
                rippleColor) {
                return inColor;
            }
            
            half calculaterRippleBlurRadius(vec2 center, vec2 fragCoord, out float ripple) {
                ripple = 1;
                return 0;
            }
            
            half4 calculateRimLight(half4 inColor, float mainSdf, vec2 fragCoord, vec2 center, vec2
                size, vec4 cornerRadius, vec2 p, vec4 radialGradientColor, float blurredSdfMask) {
                return inColor;
            }
            
            half4 calculateSpotLight(half4 inColor, float mainSdf, float yFract, vec4
                radialGradientColor, float blurredSdfMask) {
                return inColor;
            }
            
            half4 calculateGoogleColors(
                half4 inColor,
                float mainSdf,
                vec2 pRotatedEnergy,
                float2 fragCoord,
                vec2 center,
                vec2 size,
                float yFractEnergy,
                float blurredSdfMask
                ) {
                return inColor;
            }
            float dotsMask(float blurredSdfMask, vec2 p) {
    return blurredSdfMask;
}
            float calculateDotsMask(vec2 fragCoord, float yFract, float mainSdf, float
                blurredSdfMask, vec2 pMain) {
                float sinX = inDotsWaveAmplitude * sinWaves((fragCoord.x + inTime * inDotsWaveSpeed)
                    *
                    inDotsWaveFrequency);
                float dotsMask =
                    dotsMask(blurredSdfMask, pMain);
                // TODO(b/481599215): Refine dotAreaMask
                return clamp(1.0 - max(0.0, inDotsYGradientWeight) +
                    inDotsYGradientWeight * yFract, 0.0, 1.0) *
                    smoothpeak(- inDotsMaskInnerStrokeWidth - sinX, 0.0,
                    inDotsMaskOuterStrokeWidth, mainSdf) * dotsMask;
            }
            
            half4 mixDotsColor(
                vec2 fragCoord,
                vec2 center,
                float mask,
                float dotAreaMask,
                float layerHdr, // copybara: internal
                vec4 dotsColor
            ) {
                vec3 dotsRgb = dotsColor.rgb;
                dotsRgb = applyHdrBoost(dotsRgb, layerHdr); // copybara: internal
                return mask * dotAreaMask * half4(dotsRgb, dotsColor.a);
            }
            
            const vec3 hash_multiplier = vec3(0.0113, 0.00991, 769.9829189);
            const vec3 trig_hash_multiplier = vec3(12.9898, 78.233, 43758.5453);
            float simple_value_hash(vec2 uv) {
                return fract(hash_multiplier.z * fract(dot(uv, hash_multiplier.yx)));
            }

            float trig_value_hash(vec2 uv) {
                return fract(sin(dot(uv, trig_hash_multiplier.xy)) * trig_hash_multiplier.z);
            }

            // value noise with gradients: returns vec3(value, d/dx, d/dy)
            half3 value_gradient_noise(in vec2 p) {
                vec2 i = floor(p);
                vec2 f = fract(p);

                // Cubic Hermite spline and its derivative
                vec2 u = f * f * (3.0 - 2.0 * f);
                vec2 du = 6.0 * f * (1.0 - f);

                // Four corner hashes
                float a = trig_value_hash(i + vec2(0, 0));
                float b = trig_value_hash(i + vec2(1, 0));
                float c = trig_value_hash(i + vec2(0, 1));
                float d = trig_value_hash(i + vec2(1, 1));

                // polinomial constants:
                float k0 = a;
                float k1 = b - a;
                float k2 = c - a;
                float k3 = a - b - c + d;

                // The noise value
                float value = k0 + k1 * u.x + k2 * u.y + k3 * u.x * u.y;

                // The analytical gradient
                vec2 gradient = du * vec2(k1 + k3 * u.y, k2 + k3 * u.x);

                return half3(value, gradient);
            }

            half4 calculateDots(half4 inColor, float mainSdf, vec2 fragCoord, vec2 center, float
    yFract, vec2 pMain, float blurredSdfMask, vec4 dotsColor) {

    // An array of offsets to sample around a tile for the dot generation
    half2 offsets[5];
    offsets[0] = half2(0, 0);
    offsets[1] = half2(1, 0);
    offsets[2] = half2(- 1, 0);
    offsets[3] = half2(0, 1);
    offsets[4] = half2(0, - 1);
    half4 coloredDots = half4(0);

    float dotAreaMask = calculateDotsMask(fragCoord, yFract, mainSdf, blurredSdfMask,
        pMain);

    if(dotAreaMask > 0.0) {
        half2 uv = fragCoord - 0.5 * inResolution.xy;
        uv = 0.70710678118 * half2(uv.x - uv.y, uv.x + uv.y);
        half2 p = uv / inDotsGridSize;
        half2 i = floor(p);
        half2 f = fract(p);

        half mask = 0.0;
        half3 finalColor = half3(0.0);

        // We will visit a total of 5 tiles to generate a single dot. This replaces the
        // nested loops that visited 9 tiles per dot. From a geometric perspective, this
        // sampling skips the corners of the 3x3 grid that surrounds a tile.
        for(int k = 0; k < 5; k ++) {

            half2 neighborDir = offsets[k];
            half2 neighborID = i + neighborDir;
            half2 cellCenterUV = (vec2(neighborID) + 0.5) * inDotsGridSize;

            vec2 drift = inTime * vec2(inDotsMotionNoiseSpeed.xy);

            vec2 basePos = vec2(cellCenterUV) * inDotsNoiseSpatialScale;
            vec2 transformedID = rotate2d(PI * sin(inTime * inDotsNoiseRotationSpeed)) *
                basePos + drift;

            half3 n = value_gradient_noise(transformedID);
            half noiseVal = n.x;
            half2 noiseGrad = n.yz;

            half theta = TWO_PI * (noiseVal + inTime * 0.2) * inDotsMotionNoiseSpeed.z;
            half2 displacement = rotate2d(theta) * (noiseGrad *
                inDotsMotionNoiseScale);

            half manhattanDist = abs(displacement.x) + abs(displacement.y);
            displacement = displacement / (1.0 + manhattanDist /
                inDotsNoiseManhattanLimit);

            half2 circleCenter = neighborDir + displacement * inDotsMoveStrength;
            half2 relPos = f - (0.5 + circleCenter);
            half blur = inDotsBlurRadius * noiseVal;
            float radius = mix(inDotsMinRadius, inDotsMaxRadius, noiseVal);
            half circle = dots(relPos, radius, blur);
            if(circle > 0.0) {
                mask = max(mask, circle);
            }
        }
        half4 coloredDots = mixDotsColor(
            fragCoord,
            center,
            mask,
            dotAreaMask,
            inDotsHdrBoost, // copybara: internal
            dotsColor);
        return normalBlendPreMulti(inColor, coloredDots * inDotsAlpha);
    }
    return inColor;
}        half4 main(vec2 fragCoord) {
                vec4 panelColor = vec4(0.0);
vec4 radialGradientInnerColor = vec4(0.0);
vec4 radialGradientOuterColor = vec4(0.0);
vec4 rippleColor = vec4(0.0);
vec4 dotsColor = inDotsColor;
vec4 scrimColor = vec4(0.0);
vec4 outlineColor = vec4(0.0);
                vec2 center = vec2(inCenterX, inCenterY + calculateYFloat());
            vec2 size = vec2(inWidth, inHeight);
            vec4 cornerRadius = vec4(inCornerRadii);
            vec2 p = fragCoord - center;
            vec2 pRotated = calculateRotation(p);
            vec2 pRotatedEnergy = calculateRotationEnergy(p);
            float mainSdf = calculateShape(p, size, cornerRadius);
            float yFract = yFract(pRotated.y, size.y);
            float yFractEnergy = calculateYFractEnergy(p, size.y);
            float panelBlurRadius = calculatePanelBlurRadius(yFract);
            float ripple;
            float rippleBlurRadius = calculaterRippleBlurRadius(center, fragCoord, ripple);
            half4 finalColor = half4(0.0);
            half4 gradientColor = calculateGradientColor(size, center, fragCoord, yFractEnergy,
                radialGradientInnerColor, radialGradientOuterColor);

            float blurRadius = panelBlurRadius + rippleBlurRadius;
            float blurredSdfMask = smoothstep(blurRadius + 1, - blurRadius - 1, mainSdf);
            finalColor = calculatePanel(finalColor, blurredSdfMask, yFractEnergy, mainSdf,
                panelColor);
            finalColor = calculateRippleLight(finalColor, ripple, blurredSdfMask, rippleColor);
            finalColor = calculateRimLight(finalColor, mainSdf, fragCoord, center, size,
                cornerRadius, pRotated, gradientColor, blurredSdfMask);
            finalColor = calculateSpotLight(finalColor, mainSdf,
                yFractEnergy, gradientColor, blurredSdfMask);
            
                finalColor = calculateDots(finalColor, mainSdf, fragCoord, center, yFract,
                pRotated,
                blurredSdfMask,
                dotsColor);
            finalColor = calculateGoogleColors(
                finalColor, mainSdf, pRotatedEnergy, fragCoord, center, size, yFractEnergy,
                blurredSdfMask);
            finalColor = normalBlendPreMulti(finalColor, scrimColor * (inScrimAlpha *
                blurredSdfMask));

            float smoothness = 0.01;
            float outlineUpperBound = 1.0 - smoothstep(- smoothness, smoothness, mainSdf);
            float outlineLowerBound = smoothstep(- inOutlineStrokeWidth - smoothness, -
                inOutlineStrokeWidth + smoothness, mainSdf);
            float outlineMask = outlineUpperBound * outlineLowerBound;
            finalColor = normalBlendPreMulti(finalColor, outlineColor * (inOutlineAlpha *
                outlineMask));
            finalColor *= smoothstep(1.0 + inSpread, 0.0, mainSdf);
            finalColor = calculateReveal(finalColor, fragCoord);
            return finalColor;
            }"""
