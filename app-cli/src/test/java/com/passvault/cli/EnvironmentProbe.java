package com.passvault.cli;

public final class EnvironmentProbe {
    public static void main(String[] args) {
        System.out.print(System.getenv("TOKEN"));
    }
}
