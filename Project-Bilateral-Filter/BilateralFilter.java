import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;

public class BilateralFilter {

    // Parametri del filtro: se il dataset più grande è troppo veloce o troppo lento,
    // basterà regolare RADIUS (es. tra 8 e 14).
    private static final int RADIUS = 10;
    private static final double SIGMA_SPACE = 10.0;
    private static final double SIGMA_COLOR = 45.0;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            printUsage();
            return;
        }

        // Modalità 1: genera un'immagine di test (es. java BilateralFilter generate 512 img_512.png)
        if ("generate".equalsIgnoreCase(args[0])) {
            int size = Integer.parseInt(args[1]);
            String outPath = args[2];
            generateNoisyImage(size, outPath);
            System.out.println("Generata immagine " + size + "x" + size + " in " + outPath);
            return;
        }

        // Modalità 2: esecuzione filtro (es. java BilateralFilter in.png out.png 4 [verify])
        if (args.length < 3) {
            printUsage();
            return;
        }

        String inputPath = args[0];
        String outputPath = args[1];
        int threads = Integer.parseInt(args[2]);
        boolean verify = args.length >= 4 && "verify".equalsIgnoreCase(args[3]);

        // --- PARTE SEQUENZIALE 1: caricamento dati e precalcolo pesi spaziali ---
        long tSeq1Start = System.nanoTime();
        BufferedImage img = ImageIO.read(new File(inputPath));
        int width = img.getWidth();
        int height = img.getHeight();
        int[] src = img.getRGB(0, 0, width, height, null, 0, width);
        double[][] spatialWeights = precomputeSpatialWeights(RADIUS, SIGMA_SPACE);
        long tSeq1End = System.nanoTime();

        // --- PARTE PARALLELIZZABILE: applicazione filtro bilaterale ---
        long tParStart = System.nanoTime();
        int[] dst = runFilter(src, width, height, threads, spatialWeights);
        long tParEnd = System.nanoTime();

        // --- PARTE SEQUENZIALE 2: salvataggio risultato ---
        long tSeq2Start = System.nanoTime();
        BufferedImage outImg = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        outImg.setRGB(0, 0, width, height, dst, 0, width);
        ImageIO.write(outImg, "png", new File(outputPath));
        long tSeq2End = System.nanoTime();

        double seqMs = ((tSeq1End - tSeq1Start) + (tSeq2End - tSeq2Start)) / 1_000_000.0;
        double parMs = (tParEnd - tParStart) / 1_000_000.0;
        double totalMs = seqMs + parMs;

        System.out.printf("Dataset: %s (%dx%d) | Threads: %d | Seq: %.2f ms | Par: %.2f ms | Total: %.2f ms%n",
                inputPath, width, height, threads, seqMs, parMs, totalMs);

        // Verifica automatica: confronta risultato parallelo con quello sequenziale (1 thread)
        if (verify) {
            int[] expected = runFilter(src, width, height, 1, spatialWeights);
            boolean identical = Arrays.equals(expected, dst);
            System.out.println("Test di correttezza (parallelo == sequenziale): " + (identical ? "PASS" : "FAIL"));
        }
    }

    public static int[] runFilter(int[] src, int width, int height, int threads, double[][] spatialWeights) throws Exception {
        int[] dst = new int[src.length];
        double twoSigmaColorSq = 2.0 * SIGMA_COLOR * SIGMA_COLOR;

        if (threads <= 1) {
            // Versione puramente sequenziale (baseline per lo speedup)
            for (int y = 0; y < height; y++) {
                processRow(y, src, dst, width, height, spatialWeights, twoSigmaColorSq);
            }
        } else {
            // Versione parallela con numero controllato di thread tramite ForkJoinPool + parallel stream
            ForkJoinPool customPool = new ForkJoinPool(threads);
            try {
                customPool.submit(() ->
                    IntStream.range(0, height).parallel().forEach(y ->
                        processRow(y, src, dst, width, height, spatialWeights, twoSigmaColorSq)
                    )
                ).get();
            } finally {
                customPool.shutdown();
            }
        }
        return dst;
    }

    private static void processRow(int y, int[] src, int[] dst, int width, int height,
                                   double[][] spatialWeights, double twoSigmaColorSq) {
        int rowOffset = y * width;
        for (int x = 0; x < width; x++) {
            int centerPixel = src[rowOffset + x];
            int a = (centerPixel >>> 24) & 0xFF;
            int cr = (centerPixel >>> 16) & 0xFF;
            int cg = (centerPixel >>> 8) & 0xFF;
            int cb = centerPixel & 0xFF;

            double sumR = 0.0, sumG = 0.0, sumB = 0.0, sumW = 0.0;

            int yMin = Math.max(0, y - RADIUS);
            int yMax = Math.min(height - 1, y + RADIUS);
            int xMin = Math.max(0, x - RADIUS);
            int xMax = Math.min(width - 1, x + RADIUS);

            for (int ny = yMin; ny <= yMax; ny++) {
                double[] sRow = spatialWeights[ny - y + RADIUS];
                int nRowOffset = ny * width;
                for (int nx = xMin; nx <= xMax; nx++) {
                    int nPixel = src[nRowOffset + nx];
                    int nr = (nPixel >>> 16) & 0xFF;
                    int ng = (nPixel >>> 8) & 0xFF;
                    int nb = nPixel & 0xFF;

                    int dr = nr - cr;
                    int dg = ng - cg;
                    int db = nb - cb;
                    double colorDistSq = dr * dr + dg * dg + db * db;

                    double w = sRow[nx - x + RADIUS] * Math.exp(-colorDistSq / twoSigmaColorSq);
                    sumR += nr * w;
                    sumG += ng * w;
                    sumB += nb * w;
                    sumW += w;
                }
            }

            int outR = clamp((int) Math.round(sumR / sumW));
            int outG = clamp((int) Math.round(sumG / sumW));
            int outB = clamp((int) Math.round(sumB / sumW));
            dst[rowOffset + x] = (a << 24) | (outR << 16) | (outG << 8) | outB;
        }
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

    private static int clamp(int val) {
        return Math.max(0, Math.min(255, val));
    }

    private static void generateNoisyImage(int size, String outPath) throws Exception {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Random rand = new Random(42); // seed fisso per riproducibilità
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                // Sfondo a bande + rettangolo centrale per vedere i bordi preservati
                boolean inBox = x > size / 4 && x < 3 * size / 4 && y > size / 4 && y < 3 * size / 4;
                int baseR = inBox ? 200 : 40;
                int baseG = inBox ? 70 : (x * 255 / Math.max(1, size));
                int baseB = inBox ? 50 : (y * 255 / Math.max(1, size));

                int noise = rand.nextInt(51) - 25;
                int r = clamp(baseR + noise);
                int g = clamp(baseG + noise);
                int b = clamp(baseB + noise);
                img.setRGB(x, y, (255 << 24) | (r << 16) | (g << 8) | b);
            }
        }
        ImageIO.write(img, "png", new File(outPath));
    }

    private static void printUsage() {
        System.out.println("Uso:");
        System.out.println("  Genera dataset: java BilateralFilter generate <dimensione> <file_output.png>");
        System.out.println("  Applica filtro: java BilateralFilter <input.png> <output.png> <threads> [verify]");
    }
}