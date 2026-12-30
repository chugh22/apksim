package dev.apksim.art;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A method's name and descriptor, one object per VM, with what a call needs to know about the descriptor worked out
 * once. A call passes its arguments as DEX words: an int-like value or raw float bits in a long, a wide value in the
 * first of its two words, or a reference in a parallel Object array.
 */
final class MethodKey {
  static final byte INT = 0, WIDE = 1, UPPER = 2, REF = 3;

  final String name, descriptor, key, ret;
  final String[] params;
  /** Each argument word's kind, after the receiver. */
  final byte[] words;
  /** I, J, L or V. */
  final char returns;
  /** Answered by the VM for every receiver, before any DEX method: getClass, wait and notify. */
  final boolean intrinsic;

  /** The names seen with one descriptor, and what depends on that alone. An app has about five for each. */
  static final class Named {
    private final Map<String, MethodKey> names = new ConcurrentHashMap<>(4);
    private final MethodKey first;

    Named(String descriptor) { first = new MethodKey("", descriptor); }

    MethodKey key(String name) {
      MethodKey known = names.get(name);
      return known != null ? known : names.computeIfAbsent(name, n -> new MethodKey(n, first));
    }
  }

  private MethodKey(String name, MethodKey other) {
    this.name = name;
    descriptor = other.descriptor;
    key = name.concat(descriptor);
    params = other.params;
    ret = other.ret;
    words = other.words;
    returns = other.returns;
    intrinsic = key.equals("getClass()Ljava/lang/Class;") || Monitors.handles(key);
  }

  MethodKey(String name, String descriptor) {
    this.name = name;
    this.descriptor = descriptor;
    key = name.concat(descriptor);
    List<String> types = new ArrayList<>();
    int count = 0;
    int i = 1;
    while (descriptor.charAt(i) != ')') {
      int start = i;
      while (descriptor.charAt(i) == '[') i++;
      i = descriptor.charAt(i) == 'L' ? descriptor.indexOf(';', i) + 1 : i + 1;
      String t = descriptor.substring(start, i).intern();
      count += Vm.wide(t) ? 2 : 1;
      types.add(t);
    }
    params = types.toArray(String[]::new);
    ret = descriptor.substring(i + 1).intern();
    words = new byte[count];
    int w = 0;
    for (String t : params) {
      words[w++] = kind(t);
      if (Vm.wide(t)) words[w++] = UPPER;
    }
    returns = ret.equals("V") ? 'V' : letter(ret);
    intrinsic = key.equals("getClass()Ljava/lang/Class;") || Monitors.handles(key);
  }

  static byte kind(String type) { return Vm.reference(type) ? REF : Vm.wide(type) ? WIDE : INT; }
  static char letter(String type) { return Vm.reference(type) ? 'L' : Vm.wide(type) ? 'J' : 'I'; }

  @Override public String toString() { return key; }
}
