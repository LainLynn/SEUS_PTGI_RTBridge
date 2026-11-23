import java.util.*;

/**
 * Offline model of RtGiPass's light reuse (ReSTIR DI) on a flat floor (static camera: temporal = same pixel).
 * Lights have a target p(l, x) (unshadowed contribution) and a visibility fraction v(l, x) in [0, 1] (area light:
 * a shadow ray to a random point on it gets through with chance v). Truth at x: sum_l p(l, x) v(l, x).
 *
 * Variants:
 *  none      fresh pick every frame
 *  stable    store winner always, Z by target only            (current build)
 *  rtz       drop blocked winners, Z by target + visibility ray (the white blow-out build)
 *  rtzK      rtz + clamp: W at most K x the target-only-normalised W
 *  temporal  stable, own reservoir only
 */
public class ReuseSim {
    static final int N = 64, FRAMES = 400, WARM = 100, NEIGH = 3, RADIUS = 6, MCAP = 10;
    static int L;
    static double[][][] P, V; // [light][y][x]

    record Res(int light, double W, double M) {}

    public static void main(String[] a) {
        if (a.length > 0 && a[0].equals("many")) buildMany(); else buildScene();
        String[] variants = {"none", "stable", "gbhT", "tvisD10", "tvisD25", "tvisD10c4", "tvisD10c2", "tvisD25c4", "tvisD25c2"};
        System.out.printf("%-9s %8s %8s %8s %8s | %7s %7s %7s | %9s %9s%n", "variant", "biasAll", "biasLit", "biasShad", "biasEdge",
                "noise", "nShad", "blotch", "max/truth", "p999/tr");
        for (String v : variants) run(v);
    }

    static void buildScene() {
        // light 0: strong lantern above the middle; an occluder (counter) shadows x in [20, 44], y > 34 fully,
        // penumbra band of 4 px. lights 1-3: weak, spread, partly shadowed elsewhere; light 3 only reaches x < 40.
        double[][] pos = {{32, 20, 6, 40}, {5, 60, 4, 4}, {60, 55, 4, 3}, {10, 5, 5, 3}};
        L = pos.length;
        P = new double[L][N][N];
        V = new double[L][N][N];
        for (int l = 0; l < L; l++)
            for (int y = 0; y < N; y++)
                for (int x = 0; x < N; x++) {
                    double dx = x - pos[l][0], dy = y - pos[l][1], h = pos[l][2];
                    double d2 = dx * dx + dy * dy + h * h;
                    double p = pos[l][3] * h / Math.pow(d2, 1.5) * 100;
                    if (l == 3 && x >= 40) p = 0; // out of reach (tests Z by target)
                    P[l][y][x] = p;
                    double v = 1;
                    if (l == 0 && x >= 20 && x <= 44) v = clamp((34 - y) / 4.0 + 0.5);       // counter's shadow
                    if (l == 1 && x > 30 && y < 30) v = clamp((x - 40) / 3.0 + 0.5);         // wall shadow
                    if (l == 2 && y > 40 && x < 50) v = clamp((y - 48) / 3.0 + 0.5);
                    V[l][y][x] = v;
                }
    }

    /** 40 lights of mixed strength around the room, each with its own occluder shadow band. */
    static void buildMany() {
        Random r = new Random(7);
        L = 40;
        P = new double[L][N][N];
        V = new double[L][N][N];
        for (int l = 0; l < L; l++) {
            double lx = r.nextDouble() * N, ly = r.nextDouble() * N, h = 2 + r.nextDouble() * 4, I = 0.5 + r.nextDouble() * (l < 3 ? 30 : 3);
            double ang = r.nextDouble() * Math.PI, ca = Math.cos(ang), sa = Math.sin(ang), off = r.nextDouble() * 10 - 5;
            for (int y = 0; y < N; y++)
                for (int x = 0; x < N; x++) {
                    double dx = x - lx, dy = y - ly, d2 = dx * dx + dy * dy + h * h;
                    P[l][y][x] = I * h / Math.pow(d2, 1.5) * 100;
                    double side = (dx * ca + dy * sa) - off; // a straight shadow edge per light, 3 px penumbra
                    V[l][y][x] = clamp(side / 3.0 + 0.5);
                }
        }
    }

    static double clamp(double v) {
        return Math.max(0, Math.min(1, v));
    }

    static void run(String variant) {
        Random rnd = new Random(42);
        Res[][] prev = new Res[N][N], cur = new Res[N][N];
        double[][] sum = new double[N][N], sum2 = new double[N][N];
        double max = 0;
        List<Double> ratios = new ArrayList<>();
        double[][][] frameEst = new double[FRAMES][][];
        int clampK = variant.startsWith("rtz") && variant.length() > 3 ? Integer.parseInt(variant.substring(3)) : 0;
        boolean reuse = !variant.equals("none"), discard = variant.startsWith("rtz"), spatial = !variant.equals("temporal");
        for (int f = 0; f < FRAMES; f++) {
            double[][] est = new double[N][N];
            for (int y = 0; y < N; y++)
                for (int x = 0; x < N; x++) {
                    // initial candidates (all lights)
                    double wSum = 0, target = 0;
                    int sel = -1;
                    for (int l = 0; l < L; l++) {
                        double w = P[l][y][x];
                        if (w <= 0) continue;
                        wSum += w;
                        if (rnd.nextDouble() * wSum < w) { sel = l; target = w; }
                    }
                    if (variant.startsWith("tvis")) {
                        // Temporal only, target with visibility: T(y) = p(y) * V(y), V from one shadow ray per candidate
                        // (both at this surface, so the balance heuristic is M_i / sum M).
                        boolean fresh = variant.equals("tvisR");
                        double floor = variant.startsWith("tvisD") ? Integer.parseInt(variant.substring(5, 7)) / 100.0 : 0;
                        int capOverride = variant.contains("c") ? Integer.parseInt(variant.substring(variant.indexOf('c') + 1)) : 0;
                        int cap = capOverride > 0 ? capOverride : variant.length() > 4 && !fresh && floor == 0 ? Integer.parseInt(variant.substring(4)) : MCAP;
                        int[] cl = new int[2];
                        double[] cW = new double[2], cM = new double[2];
                        int c = 0;
                        if (sel >= 0 && wSum > 0) { cl[c] = sel; cW[c] = wSum / target; cM[c] = 1; c++; }
                        Res r = f > 0 ? prev[y][x] : null;
                        double mTot = 1;
                        if (r != null && r.M > 0 && r.W > 0) { cl[c] = r.light; cW[c] = r.W; cM[c] = Math.min(r.M, cap); mTot += cM[c]; c++; }
                        double gSum = 0, gT = 0;
                        int gsel = -1;
                        boolean gVis = false;
                        for (int i = 0; i < c; i++) {
                            boolean vis = rnd.nextDouble() < V[cl[i]][y][x];
                            double t = P[cl[i]][y][x] * (vis ? 1 : floor);
                            double wi = cM[i] / mTot * t * cW[i];
                            if (!(wi > 0)) continue;
                            gSum += wi;
                            if (rnd.nextDouble() * gSum < wi) { gsel = cl[i]; gT = t; gVis = vis; }
                        }
                        if (gsel < 0) { cur[y][x] = null; est[y][x] = 0; continue; }
                        cur[y][x] = new Res(gsel, gSum / gT, Math.min(mTot, cap));
                        if (floor > 0) { est[y][x] = gVis ? P[gsel][y][x] * gSum / gT : 0; continue; }
                        // tvisR: light the pixel with a second, independent ray to the winner
                        est[y][x] = fresh ? (rnd.nextDouble() < V[gsel][y][x] ? gSum : 0) : gSum;
                        continue;
                    }
                    if (variant.startsWith("gbh")) {
                        // Generalized balance heuristic: candidates = own fresh pick (M = 1, W = wSum/target) + reused
                        // reservoirs; m_i(y) = M_i p_i(y) / sum_j M_j p_j(y), p_j at reservoir j's surface (unshadowed).
                        int nb = variant.equals("gbhT") ? 0 : variant.equals("gbh2") ? 2 : variant.equals("gbh1") ? 1 : NEIGH;
                        int cap = 1 + nb + 1;
                        int[] sx = new int[cap], sy = new int[cap], sl = new int[cap];
                        double[] sW = new double[cap], sM = new double[cap];
                        int c = 0;
                        if (sel >= 0 && wSum > 0) { sx[c] = x; sy[c] = y; sl[c] = sel; sW[c] = wSum / target; sM[c] = 1; c++; }
                        else { sx[c] = x; sy[c] = y; sl[c] = -1; sW[c] = 0; sM[c] = 1; c++; }
                        if (f > 0) for (int k = 0; k < 1 + nb; k++) {
                            int px = x, py = y;
                            if (k > 0) {
                                double ang = rnd.nextDouble() * 2 * Math.PI, rad = Math.max(Math.sqrt(rnd.nextDouble()) * RADIUS, 1);
                                px = (int) Math.floor(x + Math.cos(ang) * rad + 0.5);
                                py = (int) Math.floor(y + Math.sin(ang) * rad + 0.5);
                            }
                            if (px < 0 || py < 0 || px >= N || py >= N) continue;
                            Res r = prev[py][px];
                            if (r == null || !(r.M > 0) || !(r.W > 0)) continue;
                            sx[c] = px; sy[c] = py; sl[c] = r.light; sW[c] = r.W; sM[c] = Math.min(r.M, MCAP); c++;
                        }
                        double gSum = 0, mTot = 0;
                        int gsel = -1;
                        double gTarget = 0;
                        for (int i = 0; i < c; i++) mTot += sM[i];
                        for (int i = 0; i < c; i++) {
                            if (sl[i] < 0) continue;
                            double num = sM[i] * P[sl[i]][sy[i]][sx[i]], den = 0;
                            for (int j = 0; j < c; j++) den += sM[j] * P[sl[i]][sy[j]][sx[j]];
                            if (!(den > 0) || !(num > 0)) continue;
                            double t = P[sl[i]][y][x];
                            double wi = num / den * t * sW[i];
                            if (!(wi > 0)) continue;
                            gSum += wi;
                            if (rnd.nextDouble() * gSum < wi) { gsel = sl[i]; gTarget = t; }
                        }
                        if (gsel < 0 || !(gTarget > 0)) { cur[y][x] = null; est[y][x] = 0; continue; }
                        double W = gSum / gTarget;
                        boolean visible = rnd.nextDouble() < V[gsel][y][x];
                        cur[y][x] = new Res(gsel, W, Math.min(mTot, MCAP));
                        est[y][x] = visible ? gTarget * W : 0;
                        continue;
                    }
                    double[] rM = new double[1 + NEIGH];
                    int[] rx = new int[1 + NEIGH], ry = new int[1 + NEIGH];
                    boolean[] own = new boolean[1 + NEIGH];
                    double[] rw = new double[1 + NEIGH];
                    int n = 0;
                    double mTotal = 1;
                    if (reuse && f > 0) {
                        int samples = 1 + (spatial ? NEIGH : 0);
                        for (int k = 0; k < samples; k++) {
                            int px = x, py = y;
                            if (k > 0) {
                                double ang = rnd.nextDouble() * 2 * Math.PI, rad = Math.max(Math.sqrt(rnd.nextDouble()) * RADIUS, 1);
                                px = (int) Math.floor(x + Math.cos(ang) * rad + 0.5);
                                py = (int) Math.floor(y + Math.sin(ang) * rad + 0.5);
                            }
                            if (px < 0 || py < 0 || px >= N || py >= N) continue;
                            Res r = prev[py][px];
                            if (r == null || !(r.M > 0) || !(r.W > 0)) continue;
                            double t = P[r.light][y][x];
                            double m = Math.min(r.M, MCAP);
                            rM[n] = m; rx[n] = px; ry[n] = py; own[n] = k == 0;
                            double wi = t * r.W * m;
                            rw[n] = wi;
                            n++;
                            mTotal += m;
                            if (!(wi > 0)) continue;
                            wSum += wi;
                            if (rnd.nextDouble() * wSum < wi) { sel = r.light; target = t; }
                        }
                    }
                    if (!(wSum > 0) || target <= 0) { cur[y][x] = null; est[y][x] = 0; continue; }
                    boolean visible = rnd.nextDouble() < V[sel][y][x];
                    double zT = 1; // target-only normalisation
                    for (int i = 0; i < n; i++) if (P[sel][ry[i]][rx[i]] > 0) zT += rM[i];
                    double W;
                    if (!discard) {
                        W = wSum / (zT * target);
                        cur[y][x] = new Res(sel, W, Math.min(mTotal, MCAP));
                    } else {
                        if (!visible) { cur[y][x] = null; est[y][x] = 0; continue; }
                        double z = 1;
                        for (int i = 0; i < n; i++) {
                            if (P[sel][ry[i]][rx[i]] <= 0) continue;
                            boolean seen = own[i] || rnd.nextDouble() < V[sel][ry[i]][rx[i]];
                            if (seen) z += rM[i];
                        }
                        W = wSum / (z * target);
                        if (clampK > 0) W = Math.min(W, clampK * wSum / (zT * target));
                        cur[y][x] = new Res(sel, W, Math.min(mTotal, MCAP));
                    }
                    est[y][x] = visible ? target * W : 0;
                }
            Res[][] t = prev; prev = cur; cur = t;
            frameEst[f] = est;
            if (f >= WARM)
                for (int y = 0; y < N; y++)
                    for (int x = 0; x < N; x++) {
                        double e = est[y][x];
                        sum[y][x] += e;
                        sum2[y][x] += e * e;
                        double tr = truth(x, y);
                        max = Math.max(max, e / tr);
                        ratios.add(e / tr);
                    }
        }
        int frames = FRAMES - WARM;
        double[] acc = new double[8]; // est, truth per region: all, lit, shadow, edge
        double noise = 0, noiseShad = 0;
        int nAll = 0, nShad = 0;
        for (int y = 0; y < N; y++)
            for (int x = 0; x < N; x++) {
                double mean = sum[y][x] / frames, tr = truth(x, y);
                double var = sum2[y][x] / frames - mean * mean;
                double rel = Math.sqrt(Math.max(var, 0)) / tr;
                int region = region(x, y);
                acc[0] += mean; acc[1] += tr;
                acc[2 * region] += mean; acc[2 * region + 1] += tr;
                noise += rel; nAll++;
                if (region == 2) { noiseShad += rel; nShad++; }
            }
        // blotch: per frame, 4x4 block means vs truth block means (low-frequency error a denoiser can't remove)
        double blotch = 0;
        int nb = 0;
        for (int f = WARM; f < FRAMES; f++)
            for (int by = 0; by < N; by += 4)
                for (int bx = 0; bx < N; bx += 4) {
                    double e = 0, tr = 0;
                    for (int y = by; y < by + 4; y++) for (int x = bx; x < bx + 4; x++) { e += frameEst[f][y][x]; tr += truth(x, y); }
                    blotch += Math.abs(e / tr - 1);
                    nb++;
                }
        double acc8 = 0, acc8s = 0;
        int n8 = 0, n8s = 0;
        for (int f0 = WARM; f0 + 8 <= FRAMES; f0 += 8)
            for (int y = 0; y < N; y++)
                for (int x = 0; x < N; x++) {
                    double e = 0;
                    for (int f = f0; f < f0 + 8; f++) e += frameEst[f][y][x];
                    double tr = truth(x, y), rel = (e / 8 - tr) / tr;
                    acc8 += rel * rel; n8++;
                    if (region(x, y) == 2) { acc8s += rel * rel; n8s++; }
                }
        Collections.sort(ratios);
        double p999 = ratios.get((int) (ratios.size() * 0.999));
        System.out.printf("%-10s %+7.1f%% %+7.1f%% %+7.1f%% %+7.1f%% | %7.3f %7.3f %7.3f | %9.1f %9.2f | acc8 %6.3f shadow %6.3f%n", variant,
                100 * (acc[0] / acc[1] - 1), 100 * (acc[2] / acc[3] - 1), 100 * (acc[4] / acc[5] - 1), 100 * (acc[6] / acc[7] - 1),
                noise / nAll, noiseShad / nShad, blotch / nb, max, p999, Math.sqrt(acc8 / n8), Math.sqrt(acc8s / n8s));
    }

    static double truth(int x, int y) {
        double t = 0;
        for (int l = 0; l < L; l++) t += P[l][y][x] * V[l][y][x];
        return t;
    }

    /** 1 lit by the lantern, 2 in its shadow, 3 penumbra / edge band. */
    static int region(int x, int y) {
        double v = V[0][y][x];
        if (x >= 18 && x <= 46 && v > 0.02 && v < 0.98) return 3;
        if (x >= 20 && x <= 44 && Math.abs(y - 34) <= 4) return 3;
        return v < 0.02 ? 2 : 1;
    }
}
