package com.passvault.cli;

public final class EnvironmentProbe {
    public static void main(String[] args) {
        System.out.println(System.getenv("TOKEN"));
        System.err.print(System.getenv("TOKEN"));
    }
}
