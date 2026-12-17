public static class Counter
{
    public static int Next(int value) => unchecked(value + 1);
    public static long WrongSignature(int value) => value;
    public static int WithCall(int value) => System.Math.Abs(value);
}
