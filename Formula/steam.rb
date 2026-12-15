class Steam < Formula
  desc "Coordinate a team of local coding agents"
  homepage "https://github.com/teramoby/steam"
  url "https://github.com/teramoby/steam.git",
      revision: "5e609da02a1b3a5791f74c93685baea712715302"
  version "0.1.0"
  license "Apache-2.0"

  on_macos do
    on_arm do
      depends_on "maven" => :build
      depends_on "openjdk@21"
    end

    # Homebrew's maven -> openjdk chain is arm64-only on macOS and openjdk@21
    # no longer ships Intel bottles, so Intel Macs use pinned official archives.
    on_intel do
      resource "temurin-jdk" do
        url "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_mac_hotspot_21.0.13.1_2.tar.gz"
        sha256 "1b5eff1741bb83d32e2e19aade71452bb42e40f047c01d3e178d438304c9a26d"
      end

      resource "maven" do
        url "https://archive.apache.org/dist/maven/maven-3/3.10.3/binaries/apache-maven-3.10.3-bin.tar.gz"
        mirror "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.3/apache-maven-3.10.3-bin.tar.gz"
        sha256 "b1700e1b386c37af31b844749c33b478b7074646af6bd7f399eede47538176a1"
      end
    end
  end

  on_linux do
    depends_on "maven" => :build
    depends_on "openjdk@21"
  end

  def install
    if OS.mac? && Hardware::CPU.intel?
      jdk = libexec/"jdk"
      resource("temurin-jdk").stage { jdk.install Dir["Contents/Home/*"] }
      maven = buildpath/"build-tools/maven"
      resource("maven").stage { maven.install Dir["*"] }
      ENV["JAVA_HOME"] = jdk.to_s
      cd buildpath do
        system maven/"bin/mvn", "-B", "-DskipTests", "package"
      end
      libexec.install "target/steam.jar"
      (bin/"steam").write <<~SH
        #!/bin/bash
        exec "#{jdk}/bin/java" --enable-native-access=ALL-UNNAMED -jar "#{libexec}/steam.jar" "$@"
      SH
      (bin/"steam").chmod 0755
    else
      ENV["JAVA_HOME"] = Language::Java.java_home("21").to_s
      system "mvn", "-B", "-DskipTests", "package"
      libexec.install "target/steam.jar"
      bin.write_jar_script libexec/"steam.jar", "steam", "--enable-native-access=ALL-UNNAMED", java_version: "21"
    end
    bin.install_symlink "steam" => "st"
  end

  test do
    assert_equal "steam #{version}", shell_output("#{bin}/steam --version").strip
    assert_equal shell_output("#{bin}/steam --version"), shell_output("#{bin}/st --version")
    help = shell_output("#{bin}/steam --help")
    assert_match "Usage: steam", help
    assert_equal help, shell_output("#{bin}/st --help")
  end
end
