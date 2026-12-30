# Chi phí của `HttpClientTracing` cho mỗi request

Ngày đo: 2026-12-30. Thông tin máy, fingerprint và lệnh chạy nằm trong [metadata.md](metadata.md).

**Trong một span, plugin thêm khoảng 3 µs và 3,6 KiB cho mỗi request.** Ngoài trace, không đo được khác biệt. So với
một request qua mạng nội bộ của máy (khoảng 205 µs), phần thêm này nhỏ hơn độ nhiễu của phép đo.

## Request trả lời trong bộ nhớ

`KtorClientBenchmark`, thời gian trung bình ± khoảng tin cậy 99,9%. Hai cột chỉ khác nhau ở việc có cài plugin.

| Ngữ cảnh | Không plugin | Có plugin | Thêm | Cấp phát thêm |
|---|---:|---:|---:|---:|
| Ngoài trace | 11,81 ± 0,22 µs | 11,91 ± 0,24 µs | giao nhau | 0 |
| Trong span, không adapter | 16,57 ± 0,42 µs | 19,49 ± 0,35 µs | 2,9 µs (+18%) | 3,6 KiB |
| Trong span, adapter đọc dòng log của request | 16,57 ± 0,48 µs | 20,21 ± 0,61 µs | 3,6 µs (+22%) | 4,1 KiB |

Lượt đo trước đó trên cùng mã nguồn plugin cho kết quả tương tự ở dòng thứ nhất và thứ ba (giao nhau; thêm 4,1 µs).
Ở dòng thứ hai, một fork không plugin bị nhiễu (19,3 µs so với 16,5 và 16,9 µs) nên hai khoảng giao nhau; lượt
không plugin của lần này ổn định hơn.

Phần trăm tính trên một request không có mạng, nên chỉ dùng để so sánh các lần đo với nhau.

## Request qua 127.0.0.1

`KtorLoopbackBenchmark`, trong span, không adapter, engine OkHttp giữ kết nối.

| Không plugin | Có plugin |
|---:|---:|
| 205,5 ± 15,7 µs | 212,3 ± 16,9 µs |

Hai khoảng giao nhau. Độ nhiễu khoảng 16 µs, lớn hơn phần plugin thêm vào.

## Giới hạn

- Số liệu đo trên HotSpot, không suy rộng cho Android ART hay iOS.
- Engine trong bộ nhớ trả lời ngay trên thread của nơi gọi, body hai byte. Chi phí của engine thật và của body lớn
  không nằm trong phép đo này.
- Máy có ứng dụng khác đang chạy (load average khoảng 6), nên khoảng tin cậy rộng hơn các run trước.
