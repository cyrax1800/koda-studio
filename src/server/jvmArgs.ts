export const DEFAULT_JVM_ARGS = [
  '-Xmx3g',
  '-XX:+UseG1GC',
  '-XX:G1PeriodicGCInterval=30000',
  '-XX:MinHeapFreeRatio=10',
  '-XX:MaxHeapFreeRatio=30',
  '-XX:+UseStringDeduplication',
];
