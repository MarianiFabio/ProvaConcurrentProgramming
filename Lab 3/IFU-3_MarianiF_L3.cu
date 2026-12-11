#include <iostream>
#include <fstream>
#include <iomanip>
#include <vector>
#include <string>
#include <cstring>
#include <cmath>
#include <cuda_runtime.h>
#include "nlohmann/json.hpp"

using json = nlohmann::json;

// Configurazione griglia CUDA:
// - Almeno 2 blocchi (2 >= 2)
// - Thread per blocco multiplo di 32 (64 % 32 == 0)
// - Thread totali = 128 < 300 (numero elementi)
// - 300 % 128 = 44 != 0 (non divisibile)
constexpr int BLOCKS = 2;
constexpr int THREADS_PER_BLOCK = 64;
constexpr int MAX_NAME_LEN = 64;

// Macro per il controllo degli errori CUDA
#define CUDA_CHECK(call)                                                       \
    do {                                                                       \
        cudaError_t err = (call);                                              \
        if (err != cudaSuccess) {                                              \
            std::cerr << "CUDA Error: " << cudaGetErrorString(err)             \
                      << " at " << __FILE__ << ":" << __LINE__ << std::endl;   \
            std::exit(EXIT_FAILURE);                                           \
        }                                                                      \
    } while (0)

// Struct compatibili con CUDA (POD: niente std::string)
struct ClimbData {
    char segmentName[MAX_NAME_LEN];
    int durationSeconds;
    double averageWatts;
};

struct ClimbResult {
    ClimbData originalData;
    double normalizedPower;
};

// ============================================================================
// DEVICE CODE (GPU)
// ============================================================================

__device__ double computeNormalizedPower(const ClimbData& climb) {
    double accumulatedStress = 0.0;
    // Nota: ridotto rispetto ai 50M di L1/L2 per evitare tempi troppo lunghi in FP64 su GPU.
    // Puoi aumentarlo o diminuirlo in base alla velocità della GPU sul server.
    const int STEPS = 100000;
    double frequency = 1.0 / static_cast<double>(climb.durationSeconds);

    for (int i = 0; i < STEPS; ++i) {
        double deltaWatts = sin(i * frequency) * 25.0;
        double instantaneousWatts = climb.averageWatts + deltaWatts;
        accumulatedStress += pow(instantaneousWatts, 4.0);
    }
    return pow(accumulatedStress / STEPS, 0.25);
}

__global__ void processClimbsKernel(
    const ClimbData* d_input,
    int n,
    ClimbResult* d_results,
    int* d_resultCount,
    int* d_totalDuration,
    double* d_totalWatts
) {
    // Shared memory per la riduzione delle somme all'interno del blocco
    __shared__ int s_sumDuration[THREADS_PER_BLOCK];
    __shared__ double s_sumWatts[THREADS_PER_BLOCK];

    int tid = threadIdx.x;
    int globalIdx = blockIdx.x * blockDim.x + threadIdx.x;
    int stride = gridDim.x * blockDim.x;

    // Accumulatori locali nei registri del singolo thread
    int localSumDuration = 0;
    double localSumWatts = 0.0;

    // Grid-stride loop: distribuisce tutti gli N elementi tra i thread disponibili
    for (int i = globalIdx; i < n; i += stride) {
        ClimbData item = d_input[i];
        double np = computeNormalizedPower(item);

        // Filtro: mantieni solo gli elementi con Normalized Power >= 300.0 W
        if (np >= 300.0) {
            // Prenota in modo atomico la prima posizione libera (nessun buco nell'array)
            int pos = atomicAdd(d_resultCount, 1);
            d_results[pos].originalData = item;
            d_results[pos].normalizedPower = np;

            // Aggiorna le somme parziali nei registri (zero scritture in global memory)
            localSumDuration += item.durationSeconds;
            localSumWatts += item.averageWatts;
        }
    }

    // Copia le somme parziali del thread in Shared Memory
    s_sumDuration[tid] = localSumDuration;
    s_sumWatts[tid] = localSumWatts;
    __syncthreads();

    // Riduzione parallela in Shared Memory (THREADS_PER_BLOCK è una potenza di 2)
    for (int offset = blockDim.x / 2; offset > 0; offset >>= 1) {
        if (tid < offset) {
            s_sumDuration[tid] += s_sumDuration[tid + offset];
            s_sumWatts[tid] += s_sumWatts[tid + offset];
        }
        __syncthreads();
    }

    // Solo il thread 0 di ogni blocco scrive in memoria globale (solo 2 scritture totali)
    if (tid == 0) {
        atomicAdd(d_totalDuration, s_sumDuration[0]);
        atomicAdd(d_totalWatts, s_sumWatts[0]);
    }
}

// ============================================================================
// HOST CODE (CPU)
// ============================================================================

std::vector<ClimbData> readDataFile(const std::string& filePath) {
    std::vector<ClimbData> climbs;
    std::ifstream file(filePath);

    if (!file.is_open()) {
        std::cerr << "Error: could not open file " << filePath << std::endl;
        return climbs;
    }

    try {
        json j;
        file >> j;

        for (const auto& item : j["climbs"]) {
            ClimbData climb{};
            std::string name = item.at("segmentName").get<std::string>();
            std::strncpy(climb.segmentName, name.c_str(), MAX_NAME_LEN - 1);
            climb.segmentName[MAX_NAME_LEN - 1] = '\0';

            climb.durationSeconds = item.at("durationSeconds").get<int>();
            climb.averageWatts = item.at("averageWatts").get<double>();
            climbs.push_back(climb);
        }
    } catch (const json::exception& e) {
        std::cerr << "JSON error: " << e.what() << std::endl;
    }

    return climbs;
}

void writeResultFile(
    const std::string& outputPath,
    const std::vector<ClimbResult>& results,
    int totalDuration,
    double totalWatts
) {
    std::ofstream outFile(outputPath);
    if (!outFile.is_open()) {
        std::cerr << "Error: could not create output file " << outputPath << std::endl;
        return;
    }

    outFile << std::left
            << std::setw(6)  << "No."
            << std::setw(30) << "Segment Name"
            << std::setw(15) << "Duration (s)"
            << std::setw(15) << "Avg Watts"
            << std::setw(15) << "Norm Power" << "\n";
    outFile << std::string(81, '-') << "\n";

    for (size_t i = 0; i < results.size(); ++i) {
        const auto& item = results[i];
        outFile << std::left
                << std::setw(6)  << (i + 1)
                << std::setw(30) << item.originalData.segmentName
                << std::setw(15) << item.originalData.durationSeconds
                << std::setw(15) << std::fixed << std::setprecision(1) << item.originalData.averageWatts
                << std::setw(15) << std::fixed << std::setprecision(2) << item.normalizedPower
                << "\n";
    }

    outFile << std::string(81, '-') << "\n\n";
    outFile << "Total filtered items: " << results.size() << "\n";
    outFile << "Sum of Duration (s):  " << totalDuration << "\n";
    outFile << "Sum of Avg Watts:     " << std::fixed << std::setprecision(2) << totalWatts << "\n";

    outFile.close();
}

int main() {
    const std::string inputFilename = "IFU-3_MarianiF_L3_dat.json";
    const std::string outputFilename = "IFU-3_MarianiF_L3_rez.txt";

    std::vector<ClimbData> h_input = readDataFile(inputFilename);
    int n = static_cast<int>(h_input.size());

    if (n == 0) {
        std::cerr << "No data loaded. Exiting." << std::endl;
        return 1;
    }

    int totalThreads = BLOCKS * THREADS_PER_BLOCK;
    std::cout << "Loaded " << n << " elements. Launching kernel with "
              << BLOCKS << " blocks x " << THREADS_PER_BLOCK
              << " threads (" << totalThreads << " total threads)." << std::endl;

    // Allocazione memoria su GPU
    ClimbData* d_input = nullptr;
    ClimbResult* d_results = nullptr;
    int* d_resultCount = nullptr;
    int* d_totalDuration = nullptr;
    double* d_totalWatts = nullptr;

    CUDA_CHECK(cudaMalloc(&d_input, n * sizeof(ClimbData)));
    CUDA_CHECK(cudaMalloc(&d_results, n * sizeof(ClimbResult)));
    CUDA_CHECK(cudaMalloc(&d_resultCount, sizeof(int)));
    CUDA_CHECK(cudaMalloc(&d_totalDuration, sizeof(int)));
    CUDA_CHECK(cudaMalloc(&d_totalWatts, sizeof(double)));

    // Copia dati di input su GPU e inizializzazione a 0 di contatore e somme
    CUDA_CHECK(cudaMemcpy(d_input, h_input.data(), n * sizeof(ClimbData), cudaMemcpyHostToDevice));
    CUDA_CHECK(cudaMemset(d_resultCount, 0, sizeof(int)));
    CUDA_CHECK(cudaMemset(d_totalDuration, 0, sizeof(int)));
    CUDA_CHECK(cudaMemset(d_totalWatts, 0, sizeof(double)));

    // Esecuzione del kernel
    processClimbsKernel<<<BLOCKS, THREADS_PER_BLOCK>>>(
        d_input, n, d_results, d_resultCount, d_totalDuration, d_totalWatts
    );
    CUDA_CHECK(cudaGetLastError());
    CUDA_CHECK(cudaDeviceSynchronize());

    // Lettura del contatore e delle somme dalla GPU
    int h_resultCount = 0;
    int h_totalDuration = 0;
    double h_totalWatts = 0.0;

    CUDA_CHECK(cudaMemcpy(&h_resultCount, d_resultCount, sizeof(int), cudaMemcpyDeviceToHost));
    CUDA_CHECK(cudaMemcpy(&h_totalDuration, d_totalDuration, sizeof(int), cudaMemcpyDeviceToHost));
    CUDA_CHECK(cudaMemcpy(&h_totalWatts, d_totalWatts, sizeof(double), cudaMemcpyDeviceToHost));

    // Copia solo gli elementi effettivamente filtrati
    std::vector<ClimbResult> h_results(h_resultCount);
    if (h_resultCount > 0) {
        CUDA_CHECK(cudaMemcpy(h_results.data(), d_results, h_resultCount * sizeof(ClimbResult), cudaMemcpyDeviceToHost));
    }

    // Liberazione memoria GPU
    CUDA_CHECK(cudaFree(d_input));
    CUDA_CHECK(cudaFree(d_results));
    CUDA_CHECK(cudaFree(d_resultCount));
    CUDA_CHECK(cudaFree(d_totalDuration));
    CUDA_CHECK(cudaFree(d_totalWatts));

    // Scrittura del file di output
    writeResultFile(outputFilename, h_results, h_totalDuration, h_totalWatts);

    std::cout << "Done! Filtered items: " << h_resultCount
              << " | Sum Duration: " << h_totalDuration
              << " | Sum Watts: " << std::fixed << std::setprecision(2) << h_totalWatts
              << std::endl;

    return 0;
}