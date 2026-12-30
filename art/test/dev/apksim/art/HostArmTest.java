package dev.apksim.art;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** ARM64 libraries run by the Mac's processor (HostArm): a VM's own copy of the loader, its memory and its end. */
public final class HostArmTest {
  private static final Path APK = Path.of("testapks/arm64-fixture/arm64-fixture.apk");
  private static final String MAIN = "Ldev/apksim/armprobe/Main;";

  private static void check(Object expected, Object value) {
    if (!expected.equals(value)) throw new AssertionError("expected " + expected + ", got " + value);
  }

  private static Vm vm() throws Exception {
    Apk apk = Apk.read(APK);
    Vm vm = new Vm(apk.files(), apk.manifest().packageName());
    vm.natives.enable(APK);
    if (vm.natives.armRuntime().host == null) throw new AssertionError("the libraries are interpreted");
    vm.natives.load("sensor");
    return vm;
  }

  private static void calls(Vm vm) {
    int[] samples = new int[16];
    for (int i = 0; i < 16; i++) samples[i] = 7 + i;
    check(42, vm.callStatic(MAIN, "calibrate", "([I)I", samples)); // which calls Java back
    for (int i = 0; i < 16; i++) check((7 + i) * 3 + 5, samples[i]);
    check("Sensor", vm.callStatic(MAIN, "label", "(Ljava/lang/String;)Ljava/lang/String;", "rosneS"));
  }

  private static void memory(ArmMemory mem) {
    int before = mem.used();
    long at = mem.allocate(100);
    mem.write(at, 8, 0x1122334455667788L);
    check(0x55667788L, mem.read(at, 4));
    check(0x1122334455667788L, mem.cas(at, 8, 0x1122334455667788L, 5));
    check(5L, mem.acquire(at, 8));
    mem.fill(at, 100, 9);
    check(9L, mem.read(at + 99, 1));
    mem.free(at);
    check(before, mem.used());
    // Outside every mapping: an exception of the engine's, before the processor would raise a signal.
    for (long bad : new long[]{0, 16, -1}) {
      try { mem.read(bad, 8); throw new AssertionError("read at " + bad); }
      catch (IllegalArgumentException expected) {}
    }
    // An array of Java's that native code has mapped: each side sees the other's writes at the next call.
    byte[] file = new byte[100_000];
    Arrays.fill(file, (byte) 1);
    long map = mem.allocateShared(file), again = mem.allocateShared(file);
    check(map, again);
    mem.write(map + 70_000, 1, 2);
    file[3] = 3;
    mem.sync();
    check((byte) 2, file[70_000]);
    check(3L, mem.read(map + 3, 1));
    mem.free(again);
    mem.write(map, 1, 4);
    mem.free(map); // the last one, with what was written since
    check((byte) 4, file[0]);
  }

  private static WeakReference<Vm> ended() throws Exception {
    Vm vm = vm();
    // Not calibrate, after which either way of running a library leaves a closed VM reachable.
    check("Sensor", vm.callStatic(MAIN, "label", "(Ljava/lang/String;)Ljava/lang/String;", "rosneS"));
    vm.threads.close();
    return new WeakReference<>(vm);
  }

  public static void main(String[] args) throws Exception {
    Vm one = vm(), two = vm();
    ArmRuntime first = one.natives.armRuntime(), second = two.natives.armRuntime();
    calls(one);
    calls(two);
    // Each has its own library, so its own variables.
    long a = first.elf.symbol(first.elf.load("offset"), "adjust"), b = second.elf.symbol(second.elf.load("offset"), "adjust");
    if (a == b) throw new AssertionError("two VMs share a library");
    check(8L, first.function(a, 1));
    check(0L, first.elf.symbol(first.elf.load("offset"), "nothing"));
    if (!first.elf.where(a).startsWith("liboffset.so+0x")) throw new AssertionError(first.elf.where(a));
    memory(first.mem);
    one.threads.close();
    calls(two); // the other goes on
    // A direct buffer is the memory itself.
    ByteBuffer direct = ByteBuffer.allocateDirect(64);
    direct.put(5, (byte) 77);
    long at = second.mem.host.address(direct);
    check(77L, second.mem.read(at + 5, 1));
    second.mem.write(at + 6, 1, 78);
    check((byte) 78, direct.get(6));
    two.threads.close();

    WeakReference<Vm> gone = ended();
    for (int i = 0; i < 50 && gone.get() != null; i++) { System.gc(); Thread.sleep(20); }
    if (gone.get() != null) throw new AssertionError("a closed VM is held");
    System.out.println("HostArmTest: passed");
  }
}
