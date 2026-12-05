import java.sql.*;
public class ShowCreate {
  public static void main(String[] a) throws Exception {
    String url="jdbc:mysql://"+a[0]+":"+a[1]+"/"+a[4]+"?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai";
    try (Connection c=DriverManager.getConnection(url,a[2],a[3]); Statement st=c.createStatement()) {
      try (ResultSet rs=st.executeQuery("SHOW CREATE TABLE `"+a[4]+"`.`"+a[5]+"`")) {
        rs.next(); System.out.println(rs.getString(2));
      }
      try (ResultSet rs=st.executeQuery("SELECT TABLE_COLLATION, ROW_FORMAT FROM information_schema.TABLES WHERE TABLE_SCHEMA='"+a[4]+"' AND TABLE_NAME='"+a[5]+"'")) {
        rs.next(); System.out.println("collation="+rs.getString(1)+" row_format="+rs.getString(2));
      }
    }
  }
}