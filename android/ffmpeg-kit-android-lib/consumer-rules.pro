-keep class com.arthenica.ffmpegkit.FFmpegKitWorker {
    native <methods>;
    void log(long, int, byte[]);
    void statistics(long, int, float, float, long , double, double, double);
    int safOpen(int);
    int safClose(int);
    int openFile(byte[], int);
    int checkFile(byte[], int);
}

-keep class com.arthenica.ffmpegkit.AbiDetect {
    native <methods>;
}
