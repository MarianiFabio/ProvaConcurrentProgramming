import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.Locale;

public class Benchmark {

    private static final int RADIUS = 10;
    private static final double SIGMA_SPACE = 10.0;
    private static final int REPETITIONS = 3;
    // Copre: 1 thread, potenze di 2, 8 (P-core HT), 14 (core fisici), 18 (thread logici), 24 e 32 (oversubscription)
    private static final int[] THREAD_COUNTS = {1, 2, 4, 6, 8, 12, 14, 16, 18, 24, 32};

    static class Timing {
        double seqMs;
        double parMs;
        double totalMs;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("Uso:");
            System.out.println("  Calibrazione (15s): java Benchmark calibrate");
            System.out.println("  Benchmark completo: java Benchmark run <size1> <size2> ... <size8>");
            return;
        }

        File dataDir = new File("datasets");
        if (!dataDir.exists()) dataDir.mkdirs();

        if ("calibrate".equalsIgnoreCase(args[0])) {
            runCalibration(dataDir);
        } else if ("run".equalsIgnoreCase(args[0])) {
            if (args.length < 9) {
                System.out.println("Inserisci almeno 8 dimensioni (es: java Benchmark run 16 64 128 256 512 1024 2048 3600)");
                return;
            }
            int[] sizes = new int[args.length - 1];
            for (int i = 1; i < args.length; i++) {
                sizes[i - 1] = Integer.parseInt(args[i]);
            }
            runFullBenchmark(dataDir, sizes);
        }
    }

    private static void runCalibration(File dataDir) throws Exception {
        System.out.println("=== Calibrazione in corso (circa 15 secondi) ===");
        String fWarm = ensureDataset(dataDir, 256);
        String fSmall = ensureDataset(dataDir, 16);
        String fMed = ensureDataset(dataDir, 512);
        String outTmp = new File(dataDir, "tmp_out.png").getPath();

        System.out.println("Warm-up JIT...");
        for (int i = 0; i < 3; i++) {
            executeOnce(fWarm, outTmp, 1);
            executeOnce(fWarm, outTmp, 4);
        }

        double smallSeq = 0, smallPar = 0, smallTot = 0;
        for (int i = 0; i < 3; i++) {
            Timing t = executeOnce(fSmall, outTmp, 1);
            smallSeq += t.seqMs; smallPar += t.parMs; smallTot += t.totalMs;
        }
        smallSeq /= 3; smallPar /= 3; smallTot /= 3;

        double medSeq = 0, medPar = 0, medTot = 0;
        for (int i = 0; i < 2; i++) {
            Timing t = executeOnce(fMed, outTmp, 1);
            medSeq += t.seqMs; medPar += t.parMs; medTot += t.totalMs;
        }
        medSeq /= 2; medPar /= 2; medTot /= 2;

        System.out.printf(Locale.US, "16x16   (1 thread, media 3 run): Seq=%.2f ms | Par=%.2f ms | Total=%.2f ms%n",
                smallSeq, smallPar, smallTot);
        System.out.printf(Locale.US, "512x512 (1 thread, media 2 run): Seq=%.2f ms | Par=%.2f ms | Total=%.2f ms%n",
                medSeq, medPar, medTot);

        double pixelsPerMs = (512.0 * 512.0) / medPar;
        int estFor135s = (int) (Math.round(Math.sqrt(135_000.0 * pixelsPerMs) / 100.0) * 100);
        System.out.println("Dimensione stimata per ~135 secondi (> 2 minuti) su 1 thread: " + estFor135s + "x" + estFor135s);
    }

    private static void runFullBenchmark(File dataDir, int[] sizes) throws Exception {
        System.out.println("=== Preparazione dataset ===");
        String[] files = new String[sizes.length];
        for (int i = 0; i < sizes.length; i++) {
            files[i] = ensureDataset(dataDir, sizes[i]);
        }

        String warmFile = ensureDataset(dataDir, 256);
        String outTmp = new File(dataDir, "tmp_out.png").getPath();

        System.out.println("=== Warm-up JIT ===");
        for (int i = 0; i < 3; i++) {
            executeOnce(warmFile, outTmp, 1);
            executeOnce(warmFile, outTmp, 8);
        }

        try (PrintWriter rawOut = new PrintWriter(new FileWriter("results_raw.csv"));
             PrintWriter sumOut = new PrintWriter(new FileWriter("results_summary.csv"))) {

            rawOut.println("dataset_size,pixels,threads,run,seq_ms,par_ms,total_ms");
            sumOut.println("dataset_size,pixels,threads,avg_seq_ms,avg_par_ms,avg_total_ms,speedup,efficiency");

            for (int d = 0; d < sizes.length; d++) {
                int size = sizes[d];
                long pixels = (long) size * size;
                double baseTotalMs = 0.0;

                System.out.printf(Locale.US, "%n--- Dataset %d/%d: %dx%d (%d pixel) ---%n",
                        d + 1, sizes.length, size, size, pixels);

                for (int threads : THREAD_COUNTS) {
                    double sumSeq = 0, sumPar = 0, sumTot = 0;

                    for (int r = 1; r <= REPETITIONS; r++) {
                        Timing t = executeOnce(files[d], outTmp, threads);
                        sumSeq += t.seqMs;
                        sumPar += t.parMs;
                        sumTot += t.totalMs;

                        rawOut.printf(Locale.US, "%d,%d,%d,%d,%.3f,%.3f,%.3f%n",
                                size, pixels, threads, r, t.seqMs, t.parMs, t.totalMs);
                    }
                    rawOut.flush();

                    double avgSeq = sumSeq / REPETITIONS;
                    double avgPar = sumPar / REPETITIONS;
                    double avgTot = sumTot / REPETITIONS;

                    if (threads == 1) {
                        baseTotalMs = avgTot;
                    }
                    double speedup = baseTotalMs / avgTot;
                    double efficiency = speedup / threads;

                    sumOut.printf(Locale.US, "%d,%d,%d,%.3f,%.3f,%.3f,%.4f,%.4f%n",
                            size, pixels, threads, avgSeq, avgPar, avgTot, speedup, efficiency);
                    sumOut.flush();

                    System.out.printf(Locale.US,
                            "  Threads=%2d | Seq=%8.2f ms | Par=%9.2f ms | Total=%9.2f ms | Speedup=%5.2fx | Eff=%5.1f%%%n",
                            threads, avgSeq, avgPar, avgTot, speedup, efficiency * 100.0);
                }
            }
        }
        System.out.println("\n=== Benchmark completato! Salvati results_raw.csv e results_summary.csv ===");
    }

    private static Timing executeOnce(String inputPath, String outputPath, int threads) throws Exception {
        Timing t = new Timing();

        long tSeq1Start = System.nanoTime();
        BufferedImage img = ImageIO.read(new File(inputPath));
        int width = img.getWidth();
        int height = img.getHeight();
        int[] src = img.getRGB(0, 0, width, height, null, 0, width);
        double[][] spatialWeights = precomputeSpatialWeights(RADIUS, SIGMA_SPACE);
        long tSeq1End = System.nanoTime();

        long tParStart = System.nanoTime();
        int[] dst = BilateralFilter.runFilter(src, width, height, threads, spatialWeights);
        long tParEnd = System.nanoTime();

        long tSeq2Start = System.nanoTime();
        BufferedImage outImg = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        outImg.setRGB(0, 0, width, height, dst, 0, width);
        ImageIO.write(outImg, "png", new File(outputPath));
        long tSeq2End = System.nanoTime();

        t.seqMs = ((tSeq1End - tSeq1Start) + (tSeq2End - tSeq2Start)) / 1_000_000.0;
        t.parMs = (tParEnd - tParStart) / 1_000_000.0;
        t.totalMs = t.seqMs + t.parMs;
        return t;
    }

    private static String ensureDataset(File dataDir, int size) throws Exception {
        File f = new File(dataDir, "img_" + size + ".png");
        if (!f.exists()) {
            BilateralFilter.main(new String[]{"generate", String.valueOf(size), f.getPath()});
        }
        return f.getPath();
    }

    private static double[][] precomputeSpatialWeights(int radius, double sigmaSpace) {
        int size = 2 * radius + 1;
        double[][] weights = new double[size][size];
        double twoSigmaSq = 2.0 * sigmaSpace * sigmaSpace;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                weights[dy + radius][dx + radius] = Math.exp(-(dx * dx + dy * dy) / twoSigmaSq);
            }
        }
        return weights;
    }
}