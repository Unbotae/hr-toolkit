import java.awt.GraphicsEnvironment;
public final class FontProbe {
    public static void main(String[] args) {
        String[] fonts = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames();
        if (fonts.length == 0) throw new IllegalStateException("No fonts available");
        System.out.println("FONT_FAMILIES=" + fonts.length);
    }
}
