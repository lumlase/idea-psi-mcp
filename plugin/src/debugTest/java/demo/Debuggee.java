package demo;

/** Owned debugger fixture, compiled only on the controlled Build worker. */
public final class Debuggee {
    public static void main(String[] args) throws Exception {
        int seed = 7;
        int doubled = twice(seed);
        System.out.println("debug-value=" + doubled);
        Thread.sleep(60_000);
    }

    static int twice(int value) {
        return value * 2;
    }
}
