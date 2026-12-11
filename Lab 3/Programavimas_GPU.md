tions.

## L3. Concurrent programming for graphics processors

Data files are used in the same format as during L1 and L2, however the minimum number of elements in the file is 275 (it is also possible to duplicate data by adding

identical elements). Divide the data read from the file among the selected number of GPU threads (the amount of data must not be divisible by the total number of threads; at least two blocks must be used, the number of threads per block must be a multiple of 32, and the total number of threads must be smaller than the amount of data). For each record from its data set, a GPU thread computes the selected result and, if it satisfies the selected condition, writes the element together with its result into the results array. If not all elements meet the filter condition, there must be no gaps in the results — all results must be written to the first free position in the array at the moment of writing.

On the GPU, the sums of two fields of numerical type are also computed for those elements that satisfied the filtering criterion. The sums should be found in such a way that global memory is written to as infrequently as possible. Output the obtained results and the sums to the results file. Implement the program using CUDA threads and CUDA memory management func-

Test is done on Moodle during the lab lecture. Test questions are from theory lec- tures “Memory management in C and C++”, “Concurrent programming in CUDA” and “Thrust”. Test duration — 20 minutes.

- L3a — 6 points (lecture 15)

- Test — 4 points (lecture 16)

Programs have to be presented during lab lectures not later than the deadline, pro- gram (.cu), data and result files (.txt) have to be uploaded to Moodle before presentation.

NVidia GPU is required to run CUDA programs.

CUDA can be downloaded from NVidia page. It is important to check which version of CUDA is supported by your GPU. [URL 🔗](https://developer.nvidia.com/cuda-downloads)

- 1. Create an account for MPI server:

- (a) Open stud.if.ktu.lt. [URL 🔗](https://stud.if.ktu.lt/)

- (b) Click “Registracija / Paskyros valdymas [cudalab.if.ktu.lt]” (“Registration / account management”)

- (c) Login using KTU credentials

- (d) Click “Kurti paskyrą” (“Create account”)

- (e) Your username and password will be displayed on the screen, you can use them to connect to the server

## Test

## L3 grading

## Installing CUDA on your PC with an NVidia card [URL 🔗](https://developer.nvidia.com/cuda-downloads)

## CUDA server


- 2. You can login to the server using any SSH client. For example,

- If you use PowerShell, you can connect using command ssh username@cudalab.if.ktu.lt, where username is your username.

- If you use PuTTY, provide server address cudalab.if.ktu.lt, port 22, and enter your username and password when logging in.

- If you use a Debian-based system, open terminal and execute ssh username@cudalab.if.ktu.lt, where username is your username.

- 3. Files can be uploaded to the server using any SFTP client. Class computers have FileZilla installed. Server address and credentials are the same.

Server has CUDA 12 installed, for compilation instructions see “Compiling CUDA on

Linux”. Server has nlohmann-json library installed.

## Creating CUDA projects using Visual Studio

CUDA project has to be created. It can be found by choosing CUDA in the program-

ming language select or searching for CUDA.

NVCC compiler is used. Used is similar to gcc, e. g.:

nvcc program.cu -o program

## Compiling CUDA on Linux
