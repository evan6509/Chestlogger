"""Read JVM class references and declared method signatures without loading the mod."""

from io import BytesIO


# JVMS 4.4. Utf8 and Class are handled separately. Long and Double take two slots.
POOL_WIDTH = {3: 4, 4: 4, 5: 8, 6: 8, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4,
              15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
ACC_STATIC = 0x0008


def inspect_class(data, filename, *, expected_superclass=None):
    stream = BytesIO(data)

    def read(size):
        value = stream.read(size)
        if len(value) != size:
            raise ValueError(f"Truncated class file: {filename}")
        return value

    def number(size=2):
        return int.from_bytes(read(size), "big")

    def skip_attributes():
        for _ in range(number()):
            read(2)  # attribute_name_index
            read(number(4))

    if number(4) != 0xCAFEBABE:
        raise ValueError(f"Invalid class file: {filename}")
    minor, major = number(), number()
    # The Java 25 toolchain emits 69.0. Preview classes require special launch flags.
    if (major, minor) != (69, 0):
        raise ValueError(f"Expected Java 25 class version 69.0, got {major}.{minor} in {filename}")
    count = number()
    strings, classes = {}, {}
    index = 1
    while index < count:
        tag = number(1)
        if tag == 1:
            strings[index] = read(number())
        elif tag == 7:
            classes[index] = number()
        elif tag in POOL_WIDTH:
            read(POOL_WIDTH[tag])
            if tag in (5, 6):
                index += 1
        else:
            raise ValueError(f"Invalid constant pool tag {tag} in {filename}")
        index += 1

    # Only resolve identifiers and descriptors, never arbitrary string literals.
    def text(index):
        if index not in strings:
            raise ValueError(f"Invalid UTF-8 constant index {index} in {filename}")
        return strings[index].decode("utf-8")

    read(2)  # access_flags
    this_class = number()
    if this_class not in classes or text(classes[this_class]) + ".class" != filename:
        raise ValueError(f"Wrong class identity in {filename}")
    parent = number()
    if expected_superclass and (parent not in classes or text(classes[parent]) != expected_superclass):
        raise ValueError(f"Expected superclass {expected_superclass} in {filename}")
    read(2 * number())  # interfaces
    for _ in range(number()):  # fields
        read(6)
        skip_attributes()
    methods = []
    for _ in range(number()):
        flags, name, descriptor = number(), text(number()), text(number())
        methods.append((name, descriptor, bool(flags & ACC_STATIC)))
        skip_attributes()
    skip_attributes()  # class attributes
    if stream.read(1):
        raise ValueError(f"Trailing data in {filename}")
    return {text(index) for index in classes.values()}, methods
