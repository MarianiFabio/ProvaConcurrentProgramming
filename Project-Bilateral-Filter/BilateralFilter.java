import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;

public class BilateralFilter {

    // Bilateral filter parameters (RADIUS = 10 produces a 21x21 kernel window)
    private static final int RADIUS = 10;
    private static final double SIGMA_SPACE = 10.0;
    private static final double SIGMA_COLOR = 45.0;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            printUsage();
            return;
        }

        // Mode 1: generate a synthetic noisy test image (e.g., java BilateralFilter generate 512 img_512.png)
        if ("generate".equalsIgnoreCase(args[0])) {
            int size = Integer.parseInt(args[1]);
            String outPath = args[2];
            generateNoisyImage(size, outPath);
            System.out.println("Generated " + size + "x" + size + " image at " + outPath);
            return;
        }

        // Mode 2: apply the bilateral filter (e.g., java BilateralFilter in.png out.png 4 [verify])
        if (args.length < 3) {
            printUsage();
            return;
        }

        String inputPath = args[0];
        String outputPath = args[1];
        int threads = Integer.parseInt(args[2]);
        boolean verify = args.length >= 4 && "verify".equalsIgnoreCase(args[3]);

        // --- SEQUENTIAL PART 1: load input image and precompute spatial weights ---
        long tSeq1Start = System.nanoTime();
        BufferedImage img = ImageIO.read(new File(inputPath));
        int width = img.getWidth();
        int height = img.getHeight();
        int[] src = img.getRGB(0, 0, width, height, null, 0, width);
        double[][] spatialWeights = precomputeSpatialWeights(RADIUS, SIGMA_SPACE);
        long tSeq1End = System.nanoTime();

        // --- PARALLELIZABLE PART: apply bilateral filter ---
        long tParStart = System.nanoTime();
        int[] dst = runFilter(src, width, height, threads, spatialWeights);
        long tParEnd = System.nanoTime();

        // --- SEQUENTIAL PART 2: write filtered image to disk ---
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

        // Automatic correctness test: compare parallel output with the 1-thread sequential baseline
        if (verify) {
            int[] expected = runFilter(src, width, height, 1, spatialWeights);
            boolean identical = Arrays.equals(expected, dst);
            System.out.println("Correctness test (parallel == sequential): " + (identical ? "PASS" : "FAIL"));
        }
    }

    public static int[] runFilter(int[] src, int width, int height, int threads, double[][] spatialWeights) throws Exception {
        int[] dst = new int[src.length];
        double twoSigmaColorSq = 2.0 * SIGMA_COLOR * SIGMA_COLOR;

        if (threads <= 1) {
            // Pure sequential execution (1-thread baseline without thread-pool overhead)
            for (int y = 0; y < height; y++) {
                processRow(y, src, dst, width, height, spatialWeights, twoSigmaColorSq);
            }
        } else {
            // Parallel execution with a controlled thread count via custom ForkJoinPool + parallel stream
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

    // Computes all filtered pixels in a single row; reads from shared immutable src/spatialWeights
    // and writes only to this row's exclusive slice in dst (no data races).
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

            // Clamp neighborhood bounds to image borders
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

                    // Combined spatial and color Gaussian weight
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

    // Precomputes the 2D spatial Gaussian kernel table of size (2 * radius + 1)^2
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
        Random rand = new Random(42); // fixed seed for reproducible benchmark datasets
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                // Gradient background with a sharp central square to verify edge preservation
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
        System.out.println("Usage:");
        System.out.println("  Generate dataset: java BilateralFilter generate <size> <output_file.png>");
        System.out.println("  Apply filter:     java BilateralFilter <input.png> <output.png> <threads> [verify]");
    }
}