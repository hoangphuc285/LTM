package client.network;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.io.FileNotFoundException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * Chuẩn hóa và giải thích rõ ràng các mã lỗi giao thức FTP (RFC)
 * và ngoại lệ mạng/TLS sang thông báo dễ hiểu cho người dùng.
 */
public class FTPErrorExplainer {

    public static String explainLoginError(FTPResponse resp, String username) {
        if (resp == null) {
            return "Không nhận được phản hồi xác thực từ máy chủ.";
        }
        int code = resp.getCode();
        String rawMsg = resp.getMessage() != null ? resp.getMessage().trim() : "";
        String lower = rawMsg.toLowerCase();

        if (code == 421) {
            return "Tài khoản hoặc địa chỉ IP của bạn đang bị tạm khóa do nhập sai mật khẩu quá nhiều lần.\n"
                    + "Chi tiết từ máy chủ: " + rawMsg;
        }
        if (code == 530) {
            if (lower.contains("dong thoi") || lower.contains("noi khac") || lower.contains("already logged in")) {
                return "Tài khoản '" + username + "' hiện đang đăng nhập ở một nơi khác.\n"
                        + "Hệ thống không cho phép truy cập đồng thời vào cùng một tài khoản.";
            }
            if (lower.contains("khong ton tai") || lower.contains("not found") || lower.contains("unknown user")) {
                return "Sai tài khoản: Tên đăng nhập '" + username + "' không tồn tại trên máy chủ.\n"
                        + "Gợi ý: Kiểm tra lại tên tài khoản hoặc chọn chế độ 'Ẩn danh'.";
            }
            if (lower.contains("mat khau") || lower.contains("password")) {
                return "Sai mật khẩu cho tài khoản '" + username + "'.\n"
                        + "Chi tiết: " + rawMsg;
            }
            return "Sai tài khoản hoặc mật khẩu (Mã 530).\n"
                    + "Vui lòng kiểm tra lại tên đăng nhập/mật khẩu. (" + rawMsg + ")";
        }
        if (code == 503) {
            return "Trình tự lệnh đăng nhập không hợp lệ (Mã 503): " + rawMsg;
        }
        return explain(resp);
    }

    public static String explain(FTPResponse resp) {
        if (resp == null) {
            return "Không nhận được phản hồi từ máy chủ.";
        }
        int code = resp.getCode();
        String msg = resp.getMessage() != null ? resp.getMessage().trim() : "";
        String lower = msg.toLowerCase();

        return switch (code) {
            case 421 -> "Dịch vụ tạm ngưng hoặc bị ngắt kết nối (Mã 421): "
                    + (msg.isEmpty() ? "Máy chủ quá tải hoặc phiên đăng nhập bị khóa tạm thời." : msg);
            case 425 -> "Không thể mở kênh truyền dữ liệu (Mã 425): Hãy kiểm tra lại chế độ PASV/PORT hoặc tường lửa (Firewall). (" + msg + ")";
            case 426 -> "Quá trình truyền dữ liệu bị gián đoạn giữa chừng hoặc đã bị hủy (Mã 426): " + msg;
            case 431 -> "Máy chủ từ chối đàm phán bảo mật FTPS/TLS (Mã 431): " + msg;
            case 500 -> "Lệnh không được máy chủ hỗ trợ hoặc kết nối bị ngắt (Mã 500): " + msg;
            case 501 -> "Tham số lệnh hoặc tên tệp không hợp lệ (Mã 501): " + msg;
            case 503 -> "Sai trình tự lệnh FTP (Mã 503): " + msg;
            case 530 -> "Chưa đăng nhập hoặc sai tài khoản/mật khẩu (Mã 530): " + msg;
            case 536 -> "Mức bảo vệ dữ liệu TLS không được hỗ trợ (Mã 536): " + msg;
            case 550 -> {
                if (lower.contains("anonymous") || lower.contains("read-only") || lower.contains("quyen") || lower.contains("permission")) {
                    yield "Không đủ quyền thực hiện thao tác này (Mã 550): " + msg;
                }
                if (lower.contains("traversal") || lower.contains("vuot")) {
                    yield "Truy cập bị từ chối vì đường dẫn không hợp lệ hoặc vượt ngoài thư mục cho phép (Mã 550): " + msg;
                }
                if (lower.contains("not found") || lower.contains("khong tim thay")) {
                    yield "Không tìm thấy tệp tin hoặc thư mục yêu cầu trên máy chủ (Mã 550): " + msg;
                }
                yield "Thao tác bị từ chối hoặc tệp/thư mục không tồn tại (Mã 550): " + msg;
            }
            case 552 -> "Vượt quá hạn mức dung lượng lưu trữ (Storage Quota) được cấp (Mã 552): " + msg;
            case 553 -> "Tên tệp tin không được phép trên máy chủ (Mã 553): " + msg;
            default -> "Lỗi máy chủ (Mã " + code + "): " + msg;
        };
    }

    public static String explainException(String host, int port, Exception ex) {
        if (ex == null) return "Lỗi không xác định.";
        if (ex instanceof UnknownHostException) {
            return "Không tìm thấy máy chủ '" + host + "'. Vui lòng kiểm tra lại địa chỉ IP hoặc tên miền.";
        }
        if (ex instanceof ConnectException) {
            return "Không thể kết nối đến " + host + ":" + port + " (Kết nối bị từ chối).\n"
                    + "Nguyên nhân: FTP Server chưa được khởi động, sai số cổng, hoặc bị Firewall chặn.";
        }
        if (ex instanceof SocketTimeoutException) {
            return "Hết thời gian chờ phản hồi từ " + host + ":" + port + " (Timeout).\n"
                    + "Nguyên nhân: Mạng chậm, Server bị treo hoặc bị chặn kết nối.";
        }
        if (ex instanceof SSLException) {
            return "Lỗi bảo mật FTPS (TLS Handshake thất bại): " + ex.getMessage()
                    + "\nGợi ý: Kiểm tra xem Server có bật FTPS hay đang chạy FTP thường (bỏ tick 'FTPS (TLS)' nếu kết nối FTP thường).";
        }
        if (ex instanceof FileNotFoundException) {
            return "Không tìm thấy tệp tin cục bộ: " + ex.getMessage();
        }
        if (ex instanceof EOFException) {
            return "Máy chủ đã đóng kết nối đột ngột (EOF).";
        }
        return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    }
}
