class Steam < Formula
  desc "Coordinate a team of local coding agents"
  homepage "https://github.com/teramoby/steam"
  url "https://github.com/teramoby/steam.git",
      revision: "5e609da02a1b3a5791f74c93685baea712715302"
  version "0.1.0"
  license "Apache-2.0"

  depends_on "maven" => :build
  depends_on "openjdk@21"

  def install
    ENV["JAVA_HOME"] = Language::Java.java_home("21").to_s
    system "mvn", "-B", "-DskipTests", "package"
    libexec.install "target/steam.jar"
    bin.write_jar_script libexec/"steam.jar", "steam", "--enable-native-access=ALL-UNNAMED", java_version: "21"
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
